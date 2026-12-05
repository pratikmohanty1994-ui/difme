package dev.difme.exchange.matching;

import dev.difme.exchange.kernel.BidBook;
import dev.difme.exchange.kernel.Weights;
import dev.difme.exchange.sbe.AuctionClosedDecoder;
import dev.difme.exchange.sbe.AuctionClosedEncoder;
import dev.difme.exchange.sbe.CatchUpDecoder;
import dev.difme.exchange.sbe.BidDecoder;
import dev.difme.exchange.sbe.BidEncoder;
import dev.difme.exchange.sbe.MessageHeaderDecoder;
import dev.difme.exchange.sbe.MessageHeaderEncoder;
import dev.difme.exchange.sbe.OpenAuctionDecoder;
import dev.difme.exchange.sbe.RetuneDecoder;
import dev.difme.exchange.sbe.RetuneEncoder;
import dev.difme.exchange.sbe.SnapshotAuctionDecoder;
import dev.difme.exchange.sbe.SnapshotAuctionEncoder;
import io.aeron.ExclusivePublication;
import io.aeron.Image;
import io.aeron.cluster.codecs.CloseReason;
import io.aeron.cluster.service.ClientSession;
import io.aeron.cluster.service.Cluster;
import io.aeron.cluster.service.ClusteredService;
import io.aeron.logbuffer.FragmentHandler;
import io.aeron.logbuffer.Header;
import java.util.concurrent.TimeUnit;
import org.agrona.DirectBuffer;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.IdleStrategy;
import org.agrona.concurrent.UnsafeBuffer;

/**
 * The matching engine as an Aeron Cluster service (ADR-032 step 3, ADR-033 tiers 1–2). Every input (OpenAuction, Bid,
 * Retune) arrives in the Raft-replicated log, so each member applies the same messages in the same order. The engine
 * is deterministic: an auction's window runs on cluster time (the log's timestamps), its close is a cluster timer
 * (correlation id = auction id), and nothing reads the host clock. State is therefore snapshot + replay: the snapshot
 * holds the weights and every open auction with its bids in arrival order (the timers are in the consensus module's
 * own snapshot), and the log after it replays on top.
 *
 * <p>One service serves every vertical pack: an open names its pack (an index), and the pack's weights and latency cap
 * rank it; a Retune names the pack it retunes.
 *
 * <p>A close ranks the book with the kernel ({@link BidBook}, FR-17) and sends AuctionClosed (the full ranking) to
 * every connected client session; followers send nothing (Aeron Cluster only lets the leader's egress through).
 * Single-threaded like {@link MatchingEngine}: preallocated slots and one reused buffer, no allocation per message.
 *
 * <p>Read views (ADR-033 L2): every close carries a sequence number, and the engine keeps the last {@code retain}
 * closes (they are in its snapshot too, so a restarted or new leader has them). A client that missed some (a gap in
 * the sequence, or egress lost around a leader change) sends CatchUp with its last sequence and gets the retained
 * closes after it, on its own session only. CatchUp changes no state, so every member stays identical.
 */
public final class ClusteredMatching implements ClusteredService {
    private final AuctionTable table;
    private final Weights[] weights;
    private final long[] latencyMaxMicros;
    private final int[] packOf; // by slot
    private Cluster cluster;
    private IdleStrategy idle;

    private final MessageHeaderDecoder header = new MessageHeaderDecoder();
    private final MessageHeaderEncoder headerOut = new MessageHeaderEncoder();
    private final OpenAuctionDecoder open = new OpenAuctionDecoder();
    private final BidDecoder bid = new BidDecoder();
    private final RetuneDecoder retune = new RetuneDecoder();
    private final SnapshotAuctionDecoder snapAuction = new SnapshotAuctionDecoder();
    private final AuctionClosedEncoder closed = new AuctionClosedEncoder();
    private final RetuneEncoder retuneOut = new RetuneEncoder();
    private final SnapshotAuctionEncoder snapAuctionOut = new SnapshotAuctionEncoder();
    private final BidEncoder bidOut = new BidEncoder();
    private final ExpandableArrayBuffer out = new ExpandableArrayBuffer(1024);
    private final CatchUpDecoder catchUp = new CatchUpDecoder();
    private final AuctionClosedDecoder closedIn = new AuctionClosedDecoder();
    private final RecentCloses recent;
    private long closeSeq;
    private long caughtUp;

    private long dropped, rejected, malformed;
    private boolean fromSnapshot;
    private int restoring = -1; // the slot whose bids the snapshot is restoring

    /** One pack (index 0) with these weights. */
    public ClusteredMatching(Weights weights, long latencyMaxMicros, int maxAuctions, int bidsPerAuction) {
        this(new Weights[] {weights}, new long[] {latencyMaxMicros}, maxAuctions, bidsPerAuction);
    }

    /** Packs 0..n-1 with their starting weights and latency caps (operator retunes arrive through the log). */
    public ClusteredMatching(Weights[] weights, long[] latencyMaxMicros, int maxAuctions, int bidsPerAuction) {
        this(weights, latencyMaxMicros, maxAuctions, bidsPerAuction, 1024);
    }

    /** As above, retaining the last {@code retain} closes for CatchUp. */
    public ClusteredMatching(Weights[] weights, long[] latencyMaxMicros, int maxAuctions, int bidsPerAuction, int retain) {
        if (weights.length == 0 || weights.length != latencyMaxMicros.length) throw new IllegalArgumentException("one weight set and cap per pack");
        this.weights = weights.clone();
        this.latencyMaxMicros = latencyMaxMicros.clone();
        this.table = new AuctionTable(maxAuctions, bidsPerAuction);
        this.packOf = new int[maxAuctions];
        this.recent = new RecentCloses(retain, MessageHeaderEncoder.ENCODED_LENGTH + AuctionClosedEncoder.BLOCK_LENGTH
                + AuctionClosedEncoder.RankingEncoder.sbeHeaderSize() + bidsPerAuction * AuctionClosedEncoder.RankingEncoder.sbeBlockLength());
    }

    @Override
    public void onStart(Cluster cluster, Image snapshot) {
        this.cluster = cluster;
        this.idle = cluster.idleStrategy();
        if (snapshot != null) {
            FragmentHandler h = this::onSnapshotFragment;
            while (!snapshot.isEndOfStream()) {
                idle.idle(snapshot.poll(h, 64));
            }
            restoring = -1;
            fromSnapshot = true;
        }
    }

    @Override
    public void onSessionMessage(ClientSession session, long timestamp, DirectBuffer b, int offset, int length, Header h) {
        int template = Wire.ingressTemplateOf(b, offset, length);
        if (template == Wire.MSG_BID) {
            bid.wrapAndApplyHeader(b, offset, header);
            int s = table.slot(bid.auctionId());
            if (s < 0) { dropped++; return; }
            if (table.books[s].add(bid.nodeRef(), bid.askMinor(), bid.reputation(), bid.latencyMicros()) < 0) rejected++;
        } else if (template == Wire.MSG_OPEN) {
            open.wrapAndApplyHeader(b, offset, header);
            int pack = open.pack();
            if (pack >= weights.length) { malformed++; return; }
            // the log's time unit (known once the log is live, not yet in onStart)
            long window = Math.max(1, cluster.timeUnit().convert(open.windowNanos(), TimeUnit.NANOSECONDS));
            long closeAt = timestamp + window;
            int s = table.open(open.auctionId(), open.maxAcceptableMinor(), closeAt);
            if (s == AuctionTable.DUPLICATE) { dropped++; return; }
            if (s == AuctionTable.FULL) { rejected++; return; }
            packOf[s] = pack;
            while (!cluster.scheduleTimer(open.auctionId(), closeAt)) idle.idle();
        } else if (template == Wire.MSG_RETUNE) {
            retune.wrapAndApplyHeader(b, offset, header);
            try {
                int pack = retune.pack();
                if (pack >= weights.length) throw new IllegalArgumentException("pack");
                Weights w = new Weights(retune.price(), retune.reputation(), retune.latency());
                if (retune.latencyMaxMicros() <= 0) throw new IllegalArgumentException("latency cap");
                weights[pack] = w;
                latencyMaxMicros[pack] = retune.latencyMaxMicros();
            } catch (IllegalArgumentException e) {
                malformed++; // the same on every member: the log decides, not the sender
            }
        } else if (template == Wire.MSG_CATCH_UP) {
            catchUp.wrapAndApplyHeader(b, offset, header);
            long after = catchUp.afterSeq();
            for (int i = 0, n = recent.size(); i < n; i++) {
                if (recent.seq(i) <= after) continue;
                caughtUp++;
                long r;
                while ((r = session.offer(recent.buffer, recent.offset(i), recent.length(i))) < 0 && r != ClientSession.MOCKED_OFFER
                        && !session.isClosing() && r != io.aeron.Publication.CLOSED && r != io.aeron.Publication.NOT_CONNECTED) {
                    idle.idle();
                }
            }
        } else {
            malformed++;
        }
    }

    @Override
    public void onTimerEvent(long correlationId, long timestamp) {
        int s = table.slot(correlationId);
        if (s < 0) return;
        int bids = table.books[s].size();
        int ranked = table.close(s, weights[packOf[s]], latencyMaxMicros[packOf[s]]);
        BidBook book = table.books[s];
        closed.wrapAndApplyHeader(out, 0, headerOut).auctionId(correlationId).closedAt(timestamp).bids(bids).pack(packOf[s])
                .seq(++closeSeq);
        var g = closed.rankingCount(ranked);
        for (int i = 0; i < ranked; i++) {
            int bidIx = book.atRank(i);
            g.next().nodeRef(book.node(bidIx)).askMinor(book.ask(bidIx)).score(book.score(bidIx));
        }
        int length = MessageHeaderEncoder.ENCODED_LENGTH + closed.encodedLength();
        recent.add(closeSeq, out, 0, length);
        for (ClientSession session : cluster.clientSessions()) {
            // a follower's offer is a no-op; a leader retries through back pressure, gives up on a closed session
            long r;
            while ((r = session.offer(out, 0, length)) < 0 && r != ClientSession.MOCKED_OFFER && !session.isClosing()
                    && r != io.aeron.Publication.CLOSED && r != io.aeron.Publication.NOT_CONNECTED) {
                idle.idle();
            }
        }
    }

    @Override
    public void onTakeSnapshot(ExclusivePublication snapshot) {
        for (int p = 0; p < weights.length; p++) {
            retuneOut.wrapAndApplyHeader(out, 0, headerOut).price(weights[p].price()).reputation(weights[p].reputation())
                    .latency(weights[p].latency()).latencyMaxMicros(latencyMaxMicros[p]).pack(p);
            offer(snapshot, MessageHeaderEncoder.ENCODED_LENGTH + RetuneEncoder.BLOCK_LENGTH);
        }
        for (int s = 0; s < table.capacity(); s++) {
            if (!table.active[s]) continue;
            BidBook book = table.books[s];
            snapAuctionOut.wrapAndApplyHeader(out, 0, headerOut).auctionId(table.auctionId[s])
                    .maxAcceptableMinor(table.maxAcceptable[s]).closeAt(table.closeAt[s]).bids(book.size()).pack(packOf[s]);
            offer(snapshot, MessageHeaderEncoder.ENCODED_LENGTH + SnapshotAuctionEncoder.BLOCK_LENGTH);
            for (int i = 0; i < book.size(); i++) {
                bidOut.wrapAndApplyHeader(out, 0, headerOut).auctionId(table.auctionId[s]).askMinor(book.ask(i))
                        .latencyMicros(book.latencyMicros(i)).reputation(book.reputation(i)).nodeRef(book.node(i));
                offer(snapshot, Wire.BID_LENGTH);
            }
        }
        for (int i = 0, n = recent.size(); i < n; i++) {   // oldest first, so the restore keeps the order
            while (snapshot.offer(recent.buffer, recent.offset(i), recent.length(i)) < 0) idle.idle();
        }
    }

    private void offer(ExclusivePublication p, int length) {
        while (p.offer(out, 0, length) < 0) idle.idle();
    }

    private void onSnapshotFragment(DirectBuffer b, int offset, int length, Header h) {
        header.wrap(b, offset);
        switch (header.templateId()) {
            case RetuneDecoder.TEMPLATE_ID -> {
                retune.wrapAndApplyHeader(b, offset, header);
                int p = retune.pack();
                if (p >= weights.length) throw new IllegalStateException("snapshot has pack " + p + ", this engine " + weights.length);
                weights[p] = new Weights(retune.price(), retune.reputation(), retune.latency());
                latencyMaxMicros[p] = retune.latencyMaxMicros();
            }
            case SnapshotAuctionDecoder.TEMPLATE_ID -> {
                snapAuction.wrapAndApplyHeader(b, offset, header);
                restoring = table.open(snapAuction.auctionId(), snapAuction.maxAcceptableMinor(), snapAuction.closeAt());
                if (restoring < 0) throw new IllegalStateException("snapshot does not fit: auction " + snapAuction.auctionId());
                packOf[restoring] = snapAuction.pack();
            }
            case BidDecoder.TEMPLATE_ID -> {
                bid.wrapAndApplyHeader(b, offset, header);
                if (restoring < 0 || table.auctionId[restoring] != bid.auctionId()) throw new IllegalStateException("snapshot bid out of place");
                table.books[restoring].add(bid.nodeRef(), bid.askMinor(), bid.reputation(), bid.latencyMicros());
            }
            case AuctionClosedDecoder.TEMPLATE_ID -> {
                closedIn.wrapAndApplyHeader(b, offset, header);
                long seq = closedIn.seq();
                recent.add(seq, b, offset, length);
                closeSeq = Math.max(closeSeq, seq);
            }
            default -> throw new IllegalStateException("unknown snapshot record " + header.templateId());
        }
    }

    @Override
    public void onSessionOpen(ClientSession session, long timestamp) {}

    @Override
    public void onSessionClose(ClientSession session, long timestamp, CloseReason closeReason) {}

    @Override
    public void onRoleChange(Cluster.Role newRole) {}

    @Override
    public void onTerminate(Cluster cluster) {}

    /** Opens and bids for an unknown, closed or duplicate auction. */
    public long dropped() { return dropped; }

    /** Opens refused for lack of a slot, bids refused by a full book. */
    public long rejected() { return rejected; }

    /** Ingress that was not a well-formed Open / Bid / Retune, or a Retune with invalid weights. */
    public long malformed() { return malformed; }

    /** True when this instance started from a snapshot (then replayed the log after it). */
    public boolean fromSnapshot() { return fromSnapshot; }

    public int openAuctions() { return table.openCount(); }

    /** The last close's sequence number (0 before the first). */
    public long closeSeq() { return closeSeq; }

    /** Closes resent in answer to CatchUp (this member only: a follower's offers go nowhere). */
    public long caughtUp() { return caughtUp; }

    /** The last {@code capacity} encoded closes in a ring of fixed slots (preallocated; no allocation per close). */
    static final class RecentCloses {
        final UnsafeBuffer buffer;
        private final int slot, capacity;
        private final long[] seqs;
        private final int[] lengths;
        private int head, size; // head = the oldest

        RecentCloses(int capacity, int slot) {
            if (capacity < 1) throw new IllegalArgumentException("retain at least one close");
            this.capacity = capacity;
            this.slot = slot;
            this.buffer = new UnsafeBuffer(new byte[Math.multiplyExact(capacity, slot)]);
            this.seqs = new long[capacity];
            this.lengths = new int[capacity];
        }

        void add(long seq, DirectBuffer from, int offset, int length) {
            if (length > slot) throw new IllegalStateException("close of " + length + " bytes, slot " + slot);
            int at = (head + size) % capacity;
            if (size == capacity) head = (head + 1) % capacity; else size++;
            buffer.putBytes(at * slot, from, offset, length);
            seqs[at] = seq;
            lengths[at] = length;
        }

        int size() { return size; }
        private int at(int i) { return (head + i) % capacity; }
        long seq(int i) { return seqs[at(i)]; }
        int offset(int i) { return at(i) * slot; }
        int length(int i) { return lengths[at(i)]; }
    }
}
