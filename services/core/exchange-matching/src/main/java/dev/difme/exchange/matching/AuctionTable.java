package dev.difme.exchange.matching;

import dev.difme.exchange.kernel.BidBook;
import dev.difme.exchange.kernel.Weights;
import org.agrona.collections.Long2LongHashMap;

/**
 * The open auctions of one engine (ADR-033 L1): preallocated slots (struct of arrays), a BidBook per slot, a free-slot
 * stack and a primitive id → slot map, so steady state allocates nothing. Single writer: only the engine's thread
 * (the in-process {@link MatchingEngine} or the clustered {@link ClusteredMatching}) touches it. Times are in the
 * owner's unit (host nanos in the engine, cluster time in the cluster).
 */
final class AuctionTable {
    static final int DUPLICATE = -1, FULL = -2;

    final long[] auctionId, maxAcceptable, closeAt;
    final boolean[] active;
    final BidBook[] books;
    private final int[] free;
    private int freeTop;
    private int open;
    private final Long2LongHashMap slotOf;

    AuctionTable(int maxAuctions, int bidsPerAuction) {
        auctionId = new long[maxAuctions];
        maxAcceptable = new long[maxAuctions];
        closeAt = new long[maxAuctions];
        active = new boolean[maxAuctions];
        books = new BidBook[maxAuctions];
        free = new int[maxAuctions];
        for (int i = 0; i < maxAuctions; i++) {
            books[i] = new BidBook(bidsPerAuction);
            free[i] = maxAuctions - 1 - i;
        }
        freeTop = maxAuctions;
        slotOf = new Long2LongHashMap(maxAuctions * 2, 0.5f, -1L);
    }

    /** @return the new auction's slot, {@link #DUPLICATE} when the id is already open, {@link #FULL} when no slot is free */
    int open(long id, long maxAcceptableMinor, long closeAtTime) {
        if (slotOf.get(id) >= 0) return DUPLICATE;
        if (freeTop == 0) return FULL;
        int s = free[--freeTop];
        auctionId[s] = id;
        maxAcceptable[s] = maxAcceptableMinor;
        closeAt[s] = closeAtTime;
        books[s].reset();
        active[s] = true;
        slotOf.put(id, s);
        open++;
        return s;
    }

    /** The open auction's slot, or -1. */
    int slot(long id) {
        return (int) slotOf.get(id);
    }

    /**
     * Ranks the slot's bids and frees the slot. The book stays valid until the next {@link #open}.
     *
     * @return the number of ranked bids
     */
    int close(int s, Weights w, long latencyMaxMicros) {
        BidBook book = books[s];
        int ranked = book.size() == 0 ? 0 : book.rank(maxAcceptable[s], w, latencyMaxMicros);
        active[s] = false;
        slotOf.remove(auctionId[s]);
        free[freeTop++] = s;
        open--;
        return ranked;
    }

    int openCount() {
        return open;
    }

    int capacity() {
        return books.length;
    }
}
