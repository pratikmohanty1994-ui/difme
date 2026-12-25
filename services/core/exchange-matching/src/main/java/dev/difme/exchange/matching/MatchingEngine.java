package dev.difme.exchange.matching;

import dev.difme.exchange.kernel.BidBook;
import dev.difme.exchange.kernel.Weights;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.MessageHandler;
import org.agrona.concurrent.NanoClock;
import org.agrona.concurrent.ringbuffer.RingBuffer;

/**
 * Single-writer sealed-bid auction engine (single-writer principle: only this agent's thread touches auction state,
 * so the hot path needs no locks or volatile writes). Auctions open with a window (500 ms, ADR-049); bids stream in
 * through the intake ring; when a window closes the kernel's {@link BidBook} scores and ranks the bids (FR-17) and the
 * result goes to the {@link ResultSink} on this thread.
 *
 * <p>Memory: every BidBook and all auction state are preallocated (struct of arrays plus a primitive open-addressing
 * map), so steady-state operation allocates nothing. Run it under an Agrona {@code AgentRunner} with a backoff idle
 * strategy on small hosts (a pinned busy-spin core is a production option, not a Codespace one).
 */
public final class MatchingEngine implements Agent {
    /** Receives a closed auction; the book is only valid during the call (copy what you keep). */
    @FunctionalInterface
    public interface ResultSink {
        void onClosed(long auctionId, BidBook book, int ranked);
    }

    // Volatile: the operator can retune them while the engine runs; each auction close reads one consistent pair.
    private volatile Weights weights;
    private volatile long latencyMaxMicros;
    private final RingBuffer intake;
    private final ResultSink sink;
    private final NanoClock clock;
    private final int readLimit;

    private final AuctionTable table;

    private long dropped, rejected;
    private final Wire.Decoders dec = new Wire.Decoders();
    private final MessageHandler handler = this::onMessage;

    /** New scoring weights and latency cap, used from the next auction close on (operator settings). */
    public void retune(Weights w, long latencyMaxMicros) {
        if (w == null || latencyMaxMicros <= 0) throw new IllegalArgumentException("weights and a positive latency cap are required");
        this.weights = w;
        this.latencyMaxMicros = latencyMaxMicros;
    }

    public MatchingEngine(Weights weights, long latencyMaxMicros, int maxAuctions, int bidsPerAuction,
                          RingBuffer intake, ResultSink sink, NanoClock clock, int readLimit) {
        this.weights = weights;
        this.latencyMaxMicros = latencyMaxMicros;
        this.intake = intake;
        this.sink = sink;
        this.clock = clock;
        this.readLimit = readLimit;
        table = new AuctionTable(maxAuctions, bidsPerAuction);
    }

    @Override
    public int doWork() {
        int work = intake.read(handler, readLimit);
        return work + closeExpired(clock.nanoTime());
    }

    @Override
    public String roleName() {
        return "matching-engine";
    }

    /** Messages for unknown/closed auctions (late or duplicate). */
    public long dropped() {
        return dropped;
    }

    /** Opens refused for lack of a free slot, plus bids refused by a full book. */
    public long rejected() {
        return rejected;
    }

    public int openAuctions() {
        return table.openCount();
    }

    private void onMessage(int type, DirectBuffer b, int index, int length) {
        if (type == Wire.MSG_BID) {
            var bid = dec.bid.wrapAndApplyHeader(b, index, dec.header);
            int slot = table.slot(bid.auctionId());
            if (slot < 0) { dropped++; return; }
            int added = table.books[slot].add(bid.nodeRef(), bid.askMinor(), bid.reputation(), bid.latencyMicros());
            if (added < 0) rejected++;
        } else if (type == Wire.MSG_OPEN) {
            var o = dec.open.wrapAndApplyHeader(b, index, dec.header);
            int s = table.open(o.auctionId(), o.maxAcceptableMinor(), clock.nanoTime() + o.windowNanos());
            if (s == AuctionTable.DUPLICATE) dropped++;
            else if (s == AuctionTable.FULL) rejected++;
        }
    }

    private int closeExpired(long now) {
        if (table.openCount() == 0) return 0;
        int closed = 0;
        for (int s = 0; s < table.capacity(); s++) {
            if (!table.active[s] || now < table.closeAt[s]) continue;
            long id = table.auctionId[s];
            int ranked = table.close(s, weights, latencyMaxMicros);
            closed++;
            sink.onClosed(id, table.books[s], ranked);
        }
        return closed;
    }
}
