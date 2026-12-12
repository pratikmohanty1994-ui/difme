package dev.difme.exchange.svc;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongConsumer;

/**
 * Sealed-bid auctions opened through the matching cluster that never came back closed (ADR-018). The cluster's ingress
 * accepts an open before a majority holds it; if the leader fails in between, the open is gone, and no close will ever
 * arrive. A close that was only delayed by the election arrives before the deadline: a new session or a new leader
 * asks for the closes it missed (CatchUp, ADR-033 L2). An auction still open past its close time plus the grace is
 * lost: it is closed with no award, marked as lost, and the buyer may ask again.
 *
 * <p>Tracked from any request thread; {@link #due} only on the thread that applies closes, so a lost auction and its
 * real close are never applied at once.
 */
final class LostOpens {
    private final ConcurrentHashMap<Long, Long> deadlines = new ConcurrentHashMap<>();
    private final long graceMs;

    LostOpens(long graceMs) {
        if (graceMs <= 0) throw new IllegalArgumentException("grace must be positive: " + graceMs);
        this.graceMs = graceMs;
    }

    /** An auction the engine will close at {@code closesAtMs} (host clock). */
    void track(long auctionId, long closesAtMs) {
        deadlines.put(auctionId, closesAtMs + graceMs);
    }

    /** Closed (or refused at open): no longer waited for. */
    void forget(long auctionId) {
        deadlines.remove(auctionId);
    }

    /** Hands each auction past its deadline to {@code lost} once, and forgets it; returns how many. */
    int due(long nowMs, LongConsumer lost) {
        int n = 0;
        for (var e : deadlines.entrySet()) {
            if (e.getValue() <= nowMs && deadlines.remove(e.getKey(), e.getValue())) {
                lost.accept(e.getKey());
                n++;
            }
        }
        return n;
    }

    int tracked() {
        return deadlines.size();
    }
}
