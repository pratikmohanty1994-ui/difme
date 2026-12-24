package dev.difme.exchange.matching;

import dev.difme.exchange.sbe.AuctionClosedDecoder;
import dev.difme.exchange.sbe.CatchUpEncoder;
import dev.difme.exchange.sbe.MessageHeaderDecoder;
import dev.difme.exchange.sbe.MessageHeaderEncoder;
import io.aeron.cluster.client.AeronCluster;
import io.aeron.cluster.client.EgressListener;
import io.aeron.logbuffer.Header;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.EpochClock;
import org.agrona.concurrent.UnsafeBuffer;

/**
 * The clustered engine's output for one client (ADR-033 L2): an Agent that polls the cluster's egress, decodes each
 * AuctionClosed and hands its ranking to the sink on this thread, and keeps the client's session alive. Leader changes
 * are followed by the client itself (AeronCluster reconnects its ingress to the new leader); a client whose session is
 * gone is replaced by its {@link ClusterConnection}, and the new session asks for what it missed.
 *
 * <p>Resuming (ADR-033 L2): the view remembers the sequence up to which it has seen every record ({@code complete}).
 * When a record arrives after a gap, a session is replaced, or a new leader takes over (whose egress may have started
 * before this client followed it), it sends CatchUp with that sequence, and the engine resends the records after it.
 * Sending the request moves nothing: until the answer has arrived whole, a new leader or session is asked again from
 * the same place. A new leader or session is asked once more after {@link #RECHECK_MS}, since an engine's first offers
 * go nowhere until its publication to this client connects. The same close can therefore arrive twice: the sink must
 * ignore a close it has already applied (exchange-svc does: a close for an auction it no longer has open is dropped).
 */
public final class ClusterEgress implements Agent, EgressListener {
    /** A closed auction of pack {@code pack}; the ranking is valid only during the call. */
    @FunctionalInterface
    public interface Sink {
        void onClosed(int pack, long auctionId, Ranking ranking);

        /** With the close's sequence (0 from an engine before schema 3), cluster time and bids received. */
        default void onClosed(int pack, long auctionId, Ranking ranking, long seq, long closedAt, int bids) {
            onClosed(pack, auctionId, ranking);
        }

        /**
         * What a pack's order book did (CLOB): kind 0 fill (orderId = the intent, counterOrderId = the offer), 1 rested,
         * 2 done, 3 rejected; reason = OrderBook.Reason / Reject ordinal. May repeat after a CatchUp, like a close.
         */
        default void onBookEvent(int pack, long seq, long at, int kind, long orderId, int side, int owner, long counterOrderId,
                                 int counterOwner, int priceBps, long quantityMinor, long remainingMinor, int reason) {}

        /** A state record's newest version (ADR-033 L2: mandates, settings); repeats after a CatchUp. */
        default void onState(int kind, String key, String body) {}
    }

    private static final long KEEPALIVE_MS = 1_000;
    static final long RECHECK_MS = 5_000;
    private ClusterConnection connection;
    private AeronCluster cluster;  // the session being polled (agent thread only)
    private final Sink sink;
    private final EpochClock clock;
    private long nextKeepAlive, recheckAt; // recheckAt: when to ask a new leader or session once more (0: no need)
    private final MessageHeaderDecoder header = new MessageHeaderDecoder();
    private final AuctionClosedDecoder closed = new AuctionClosedDecoder();
    private final dev.difme.exchange.sbe.BookEventDecoder event = new dev.difme.exchange.sbe.BookEventDecoder();
    private final dev.difme.exchange.sbe.StateRecordDecoder state = new dev.difme.exchange.sbe.StateRecordDecoder();
    private final Decoded ranking = new Decoded();
    private final UnsafeBuffer catchUpBuf = new UnsafeBuffer(new byte[MessageHeaderEncoder.ENCODED_LENGTH + CatchUpEncoder.BLOCK_LENGTH]);
    private final CatchUpEncoder catchUp = new CatchUpEncoder();
    private final MessageHeaderEncoder headerOut = new MessageHeaderEncoder();
    private long lastSeq;          // the highest close sequence seen (0: none yet)
    private long complete = -1;    // every record up to here has been seen, or was held by the caller (-1: not known yet)
    private volatile long pendingCatchUp = -1; // a CatchUp(afterSeq) still to send (ingress back pressure), or -1
    private static final java.lang.invoke.VarHandle PENDING;
    static {
        try {
            PENDING = java.lang.invoke.MethodHandles.lookup().findVarHandle(ClusterEgress.class, "pendingCatchUp", long.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
    private long gaps, catchUps;

    public ClusterEgress(Sink sink, EpochClock clock) {
        this.sink = sink;
        this.clock = clock;
    }

    /** Set once the client is connected (the client's context takes this listener before it exists). */
    public void attach(AeronCluster cluster) {
        attach(ClusterConnection.of(cluster));
    }

    /** Polls whichever client the connection holds, and drives its reconnects; set before the agent starts. */
    public void attach(ClusterConnection connection) {
        this.connection = connection;
    }

    @Override
    public int doWork() {
        if (connection == null) return 0;
        AeronCluster c = connection.poll();
        if (c == null) return 0;
        int work = 0;
        if (c != cluster) {
            // a new session (not the first): whatever closed while this client was away is asked for
            if (cluster != null && complete >= 0) want(complete);
            cluster = c;
            recheckAt = clock.time() + RECHECK_MS;
            nextKeepAlive = 0;
            work++;
        }
        work += c.pollEgress();
        if (c.isClosed()) return work;      // the poll saw the session end: the connection replaces it next time
        long now = clock.time();
        if (recheckAt != 0 && now >= recheckAt) {
            recheckAt = 0;
            if (complete >= 0) want(complete);
        }
        long after = pendingCatchUp;
        if (after >= 0) {
            catchUp.wrapAndApplyHeader(catchUpBuf, 0, headerOut).afterSeq(after);
            if (c.offer(catchUpBuf, 0, catchUpBuf.capacity()) > 0) {
                PENDING.compareAndSet(this, after, -1L); // unless a newer request came meanwhile
                lastSeq = Math.max(lastSeq, after);
                complete = complete < 0 ? after : Math.min(complete, after);
                catchUps++;
                work++;
            }
        }
        if (now >= nextKeepAlive && c.sendKeepAlive()) {
            nextKeepAlive = now + KEEPALIVE_MS;
            work++;
        }
        return work;
    }

    @Override
    public String roleName() {
        return "matching-cluster-egress";
    }

    @Override
    public void onMessage(long clusterSessionId, long timestamp, DirectBuffer b, int offset, int length, Header h) {
        if (length < MessageHeaderDecoder.ENCODED_LENGTH) return;
        header.wrap(b, offset);
        if (header.schemaId() != MessageHeaderDecoder.SCHEMA_ID) return;
        if (header.templateId() == dev.difme.exchange.sbe.BookEventDecoder.TEMPLATE_ID) {
            var e = event.wrapAndApplyHeader(b, offset, header);
            sequenced(e.seq());
            sink.onBookEvent(e.pack(), e.seq(), e.at(), e.kind(), e.orderId(), e.side(), e.owner(), e.counterOrderId(),
                    e.counterOwner(), e.priceBps(), e.quantityMinor(), e.remainingMinor(), e.reason());
            return;
        }
        if (header.templateId() == dev.difme.exchange.sbe.StateRecordDecoder.TEMPLATE_ID) {
            var st = state.wrapAndApplyHeader(b, offset, header);
            int kind = st.kind();
            String key = st.key();
            sink.onState(kind, key, st.body());
            return;
        }
        if (header.templateId() != AuctionClosedDecoder.TEMPLATE_ID) return;
        closed.wrapAndApplyHeader(b, offset, header);
        long auctionId = closed.auctionId();
        long seq = closed.seq();
        if (seq != AuctionClosedDecoder.seqNullValue()) sequenced(seq);
        int bids = closed.bids();
        long closedAt = closed.closedAt();
        int pack = closed.pack();
        ranking.load(closed.ranking());
        sink.onClosed(pack, auctionId, ranking, seq == AuctionClosedDecoder.seqNullValue() ? 0 : seq, closedAt, bids);
    }

    /**
     * Closes and book events share one sequence: a gap in it asks for what was missed. An answer repeats the records in
     * order up to the newest one seen, so that one arriving again means everything the engine still had is here (what
     * it no longer retains cannot be had from it, and is not asked for again).
     */
    private void sequenced(long seq) {
        if (complete < 0 || seq == complete + 1 || seq == lastSeq) complete = Math.max(complete, seq);
        else if (seq > lastSeq + 1) {
            gaps++;
            want(complete);
        }
        lastSeq = Math.max(lastSeq, seq);
    }

    @Override
    public void onNewLeader(long clusterSessionId, long leadershipTermId, int leaderMemberId, String ingressEndpoints) {
        if (complete >= 0) want(complete); // closes the new leader sent before this client followed it
        recheckAt = clock.time() + RECHECK_MS;
    }

    /**
     * Asks for every retained close after {@code afterSeq} (e.g. 0 at start, to rebuild a view, or the last one the
     * caller still has). The caller holds everything up to {@code afterSeq}, so once it is sent, gaps, new leaders and
     * new sessions are counted from there. Any thread.
     */
    public void requestCatchUp(long afterSeq) {
        want(Math.max(0, afterSeq));
    }

    /** Records a CatchUp to send; two pending requests merge into the earlier one, which covers both. */
    private void want(long after) {
        long cur;
        do {
            cur = pendingCatchUp;
            if (cur >= 0 && cur <= after) return;
        } while (!PENDING.compareAndSet(this, cur, after));
    }

    /** The highest close sequence seen. */
    public long lastSeq() { return lastSeq; }

    /** Every record up to this sequence has been seen (-1 before the first). */
    public long complete() { return complete; }

    /** Gaps seen in the close sequence (each answered with a CatchUp). */
    public long gaps() { return gaps; }

    /** The CatchUp still to be sent (-1: none). */
    long pendingCatchUp() { return pendingCatchUp; }

    /** CatchUp requests sent. */
    public long catchUps() { return catchUps; }

    /** The decoded ranking, copied into preallocated arrays that grow only when a bigger auction arrives. */
    private static final class Decoded implements Ranking {
        int ranked;
        int[] node = new int[16];
        long[] ask = new long[16];
        double[] score = new double[16];

        void load(AuctionClosedDecoder.RankingDecoder g) {
            int n = g.count();
            if (n > node.length) {
                node = new int[n];
                ask = new long[n];
                score = new double[n];
            }
            int i = 0;
            while (g.hasNext()) {
                g.next();
                node[i] = g.nodeRef();
                ask[i] = g.askMinor();
                score[i] = g.score();
                i++;
            }
            ranked = n;
        }

        @Override public int ranked() { return ranked; }
        @Override public int node(int rank) { return node[rank]; }
        @Override public long ask(int rank) { return ask[rank]; }
        @Override public double score(int rank) { return score[rank]; }
    }
}
