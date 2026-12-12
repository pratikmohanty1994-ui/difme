package dev.difme.exchange.matching;

import dev.difme.exchange.kernel.BidBook;
import dev.difme.exchange.kernel.OrderBook;
import dev.difme.exchange.sbe.BookEventDecoder;
import dev.difme.exchange.sbe.BookEventEncoder;
import dev.difme.exchange.sbe.CancelOrderDecoder;
import dev.difme.exchange.sbe.PlaceOrderDecoder;
import dev.difme.exchange.sbe.SnapshotOrderDecoder;
import dev.difme.exchange.sbe.SnapshotOrderEncoder;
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
 *
 * <p>CLOB (ADR-018): each pack also has a continuous limit order book ({@link OrderBook}): PlaceOrder (a partner's
 * standing offer or a buyer's intent) and CancelOrder arrive in the log like everything else; what the book does
 * (fills, rests, dones, rejects) goes out as BookEvent in the same sequence as the closes, retained for CatchUp too, so
 * a client that missed a fill gets it back. Resting orders are in the snapshot (SnapshotOrder, in priority order).
 */
public final class ClusteredMatching implements ClusteredService {
    private final AuctionTable table;
    private final Weights[] weights;
    private final long[] latencyMaxMicros;
    private final int[] packOf; // by slot
    private Cluster cluster;
    private volatile Cluster.Role role = Cluster.Role.FOLLOWER;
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

    private final OrderBook[] books;
    private final PlaceOrderDecoder place = new PlaceOrderDecoder();
    private final CancelOrderDecoder cancel = new CancelOrderDecoder();
    private final SnapshotOrderDecoder snapOrder = new SnapshotOrderDecoder();
    private final SnapshotOrderEncoder snapOrderOut = new SnapshotOrderEncoder();
    private final BookEventEncoder event = new BookEventEncoder();
    private final BookEventDecoder eventIn = new BookEventDecoder();
    private final Events events = new Events();
    private final ExpandableArrayBuffer eventBuf = new ExpandableArrayBuffer(128);
    private long bookEvents;
    /** ADR-033 L2: the newest state record per (kind, key), as its encoded message (not on the matching path). */
    private final java.util.LinkedHashMap<String, byte[]> states = new java.util.LinkedHashMap<>();
    private final dev.difme.exchange.sbe.StateRecordDecoder stateIn = new dev.difme.exchange.sbe.StateRecordDecoder();
    private final UnsafeBuffer stateView = new UnsafeBuffer(new byte[0]);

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
        this(weights, latencyMaxMicros, maxAuctions, bidsPerAuction, retain, 4_096, 10_000);
    }

    /** As above, with each pack's order book holding up to {@code bookOrders} resting orders priced 0..maxBps. */
    public ClusteredMatching(Weights[] weights, long[] latencyMaxMicros, int maxAuctions, int bidsPerAuction, int retain,
                             int bookOrders, int maxBps) {
        if (weights.length == 0 || weights.length != latencyMaxMicros.length) throw new IllegalArgumentException("one weight set and cap per pack");
        this.weights = weights.clone();
        this.latencyMaxMicros = latencyMaxMicros.clone();
        this.table = new AuctionTable(maxAuctions, bidsPerAuction);
        this.packOf = new int[maxAuctions];
        this.recent = new RecentCloses(retain, Math.max(Wire.BOOK_EVENT_LENGTH, MessageHeaderEncoder.ENCODED_LENGTH + AuctionClosedEncoder.BLOCK_LENGTH
                + AuctionClosedEncoder.RankingEncoder.sbeHeaderSize() + bidsPerAuction * AuctionClosedEncoder.RankingEncoder.sbeBlockLength()));
        this.books = new OrderBook[weights.length];
        for (int p = 0; p < books.length; p++) books[p] = new OrderBook(bookOrders, maxBps);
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
        // a log line (ADR-018): the cluster check reads where a restarted member's state came from
        System.out.printf("engine start: member %d from %s (before the log replays: %d auctions open, close sequence %d)%n",
                cluster.memberId(), fromSnapshot ? "a snapshot" : "the log alone", openAuctions(), closeSeq());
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
        } else if (template == Wire.MSG_PLACE) {
            place.wrapAndApplyHeader(b, offset, header);
            int pack = place.pack();
            if (pack >= books.length || place.side() > 1) { malformed++; return; }
            events.begin(pack, timestamp);
            if (place.side() == OrderBook.OFFER) {
                books[pack].offer(place.orderId(), place.owner(), place.priceBps(), place.quantityMinor(), place.maxTicketMinor(), events);
            } else {
                books[pack].intent(place.orderId(), place.owner(), place.priceBps(), place.quantityMinor(), place.immediateOrCancel() == 1, events);
            }
        } else if (template == Wire.MSG_CANCEL) {
            cancel.wrapAndApplyHeader(b, offset, header);
            int pack = cancel.pack();
            if (pack >= books.length) { malformed++; return; }
            events.begin(pack, timestamp);
            books[pack].cancel(cancel.orderId(), events);
        } else if (template == Wire.MSG_STATE) {
            byte[] copy = new byte[length];
            b.getBytes(offset, copy);
            states.remove(stateKey(b, offset));   // re-insert: the map keeps the order of last change
            states.put(stateKey(b, offset), copy);
            stateView.wrap(copy);
            for (ClientSession s2 : cluster.clientSessions()) offerTo(s2, stateView, copy.length);
        } else if (template == Wire.MSG_CATCH_UP) {
            catchUp.wrapAndApplyHeader(b, offset, header);
            long after = catchUp.afterSeq();
            for (byte[] st : states.values()) {   // a view catching up first gets every record's newest version
                stateView.wrap(st);
                offerTo(session, stateView, st.length);
            }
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
        broadcast(closeSeq, out, length);
    }

    /** Retains an output record for CatchUp and sends it to every client session. */
    private void broadcast(long seq, DirectBuffer b, int length) {
        recent.add(seq, b, 0, length);
        for (ClientSession session : cluster.clientSessions()) {
            // a follower's offer is a no-op; a leader retries through back pressure, gives up on a closed session
            long r;
            while ((r = session.offer(b, 0, length)) < 0 && r != ClientSession.MOCKED_OFFER && !session.isClosing()
                    && r != io.aeron.Publication.CLOSED && r != io.aeron.Publication.NOT_CONNECTED) {
                idle.idle();
            }
        }
    }

    private String stateKey(DirectBuffer b, int offset) {
        stateIn.wrapAndApplyHeader(b, offset, header);
        return stateIn.kind() + "\u0000" + stateIn.key();
    }

    private void offerTo(ClientSession session, DirectBuffer b, int length) {
        long r;
        while ((r = session.offer(b, 0, length)) < 0 && r != ClientSession.MOCKED_OFFER && !session.isClosing()
                && r != io.aeron.Publication.CLOSED && r != io.aeron.Publication.NOT_CONNECTED) {
            idle.idle();
        }
    }

    /** The order books' outcomes as BookEvent records (one reused buffer; no allocation). */
    private final class Events implements OrderBook.Listener {
        private int pack;
        private long at;

        void begin(int pack, long at) {
            this.pack = pack;
            this.at = at;
        }

        private BookEventEncoder next(int kind) {
            bookEvents++;
            return event.wrapAndApplyHeader(eventBuf, 0, headerOut).seq(++closeSeq).at(at).pack(pack).kind((short) kind)
                    .orderId(0).counterOrderId(0).quantityMinor(0).remainingMinor(0).owner(0).counterOwner(0).priceBps(0)
                    .side((short) 0).reason((short) 0);
        }

        private void send() {
            broadcast(closeSeq, eventBuf, Wire.BOOK_EVENT_LENGTH);
        }

        @Override
        public void onFill(long intentId, int buyer, long offerId, int partner, int priceBps, long amountMinor, long offerRemainingMinor) {
            next(0).orderId(intentId).owner(buyer).counterOrderId(offerId).counterOwner(partner).priceBps(priceBps)
                    .quantityMinor(amountMinor).remainingMinor(offerRemainingMinor).side((short) OrderBook.INTENT);
            send();
        }

        @Override
        public void onRested(long orderId, byte side, int priceBps, long quantityMinor) {
            next(1).orderId(orderId).side(side).priceBps(priceBps).quantityMinor(quantityMinor);
            send();
        }

        @Override
        public void onDone(long orderId, byte side, OrderBook.Reason reason) {
            next(2).orderId(orderId).side(side).reason((short) reason.ordinal());
            send();
        }

        @Override
        public void onRejected(long orderId, OrderBook.Reject reject) {
            rejected++;
            next(3).orderId(orderId).reason((short) reject.ordinal());
            send();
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
        for (byte[] st : states.values()) {                // state records, oldest change first
            while (snapshot.offer(new UnsafeBuffer(st), 0, st.length) < 0) idle.idle();
        }
        for (int p = 0; p < books.length; p++) {           // resting orders, in priority order
            final int pack = p;
            books[p].forEachOrder((orderId, side, owner, priceBps, quantity, maxTicket) -> {
                snapOrderOut.wrapAndApplyHeader(out, 0, headerOut).orderId(orderId).quantityMinor(quantity)
                        .maxTicketMinor(maxTicket).owner(owner).priceBps(priceBps).pack(pack).side(side);
                offer(snapshot, MessageHeaderEncoder.ENCODED_LENGTH + SnapshotOrderEncoder.BLOCK_LENGTH);
            });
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
            case BookEventDecoder.TEMPLATE_ID -> {
                eventIn.wrapAndApplyHeader(b, offset, header);
                long seq = eventIn.seq();
                recent.add(seq, b, offset, length);
                closeSeq = Math.max(closeSeq, seq);
            }
            case dev.difme.exchange.sbe.StateRecordDecoder.TEMPLATE_ID -> {
                byte[] copy = new byte[length];
                b.getBytes(offset, copy);
                states.put(stateKey(b, offset), copy);
            }
            case SnapshotOrderDecoder.TEMPLATE_ID -> {
                snapOrder.wrapAndApplyHeader(b, offset, header);
                int p = snapOrder.pack();
                if (p >= books.length) throw new IllegalStateException("snapshot has an order for pack " + p);
                books[p].restore(snapOrder.orderId(), (byte) snapOrder.side(), snapOrder.owner(), snapOrder.priceBps(),
                        snapOrder.quantityMinor(), snapOrder.maxTicketMinor());
            }
            default -> throw new IllegalStateException("unknown snapshot record " + header.templateId());
        }
    }

    @Override
    public void onSessionOpen(ClientSession session, long timestamp) {}

    @Override
    public void onSessionClose(ClientSession session, long timestamp, CloseReason closeReason) {}

    @Override
    public void onRoleChange(Cluster.Role newRole) {
        role = newRole;
        // a log line for the operator and the cluster check to find the leader by (ADR-018); not service state
        System.out.printf("engine role: %s (member %d)%n", newRole, cluster == null ? -1 : cluster.memberId());
    }

    /** This member's role now (FOLLOWER until the consensus module says otherwise). */
    public Cluster.Role role() {
        return role;
    }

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

    /** A pack's order book (read it only on the service thread, or once the service is stopped). */
    public OrderBook book(int pack) { return books[pack]; }

    /** State records held (the newest per kind and key). */
    public int stateRecords() { return states.size(); }

    /** BookEvent records sent (fills, rests, dones, rejects). */
    public long bookEvents() { return bookEvents; }

    /** The last output's sequence number, closes and book events alike (0 before the first). */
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
