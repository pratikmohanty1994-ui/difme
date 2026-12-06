package dev.difme.exchange.kernel;

/**
 * The continuous limit order book (CLOB, ADR-018) beside the SBBA auction: buying partners post standing liquidity,
 * buyers' intents take it at once instead of waiting for a sealed-bid window.
 *
 * <p>What it trades (one book per vertical pack): <b>funding of a purchase, priced as a yield in basis points of the
 * principal A</b>. An <i>offer</i> (the ask side) is a partner's standing liquidity: a yield it wants, the capital it
 * commits (capacity, minor units) and the largest single purchase it takes (max ticket). An <i>intent</i> (the bid
 * side) is a buyer's order: the principal A and the most yield the buyer gives up. One purchase is bought by one
 * partner, so an intent fills all-or-none against a single offer; an offer fills partially, purchase by purchase,
 * until its capacity is spent.
 *
 * <p>Priority: price, then time. A lower yield is the better offer, a higher one the better intent. An incoming order
 * crosses the resting side from its best level, oldest first, and skips a resting order it cannot fill whole (an offer
 * with too little capacity or too small a ticket for the intent; an intent too large for the incoming offer), so
 * priority is kept among the orders that can trade. The trade price is the resting order's (the maker's). An intent
 * that does not fill rests (good till cancelled) or, immediate-or-cancel, is cancelled.
 *
 * <p>Hot path (HFT-grade, the single-writer principle like {@link BidBook}): orders live in preallocated
 * struct-of-arrays slots linked FIFO per price level; price levels are indexed directly by yield (0..maxBps); the
 * order-id index is a primitive open-addressing table with backward-shift deletion. {@link #offer}, {@link #intent}
 * and {@link #cancel} allocate nothing; results go to a {@link Listener} on the caller's thread. Deterministic (no
 * clock, no randomness): the same inputs in the same order give the same book on every cluster member.
 */
public final class OrderBook {
    public static final byte OFFER = 0, INTENT = 1;

    /** Outcomes of one call, on the caller's thread, in order. */
    public interface Listener {
        /** A trade: intent {@code intentId} (buyer {@code buyer}) bought by offer {@code offerId} (partner). */
        void onFill(long intentId, int buyer, long offerId, int partner, int priceBps, long amountMinor, long offerRemainingMinor);

        /** The order now rests in the book with this quantity. */
        default void onRested(long orderId, byte side, int priceBps, long quantityMinor) {}

        /** The order left the book (or never entered it): cancelled, immediate-or-cancel unfilled, or spent. */
        default void onDone(long orderId, byte side, Reason reason) {}

        /** The order was refused (BOOK_FULL after fills: what it traded stands, the rest does not rest). */
        default void onRejected(long orderId, Reject reject) {}
    }

    public enum Reason { FILLED, CANCELLED, UNFILLED_IOC, CAPACITY_SPENT }

    public enum Reject { DUPLICATE_ID, BOOK_FULL, BAD_PRICE, BAD_QUANTITY, UNKNOWN_ORDER }

    /** Visits orders in priority order (best level first, oldest first): what a snapshot records. */
    @FunctionalInterface
    public interface OrderVisitor {
        void order(long orderId, byte side, int owner, int priceBps, long quantityMinor, long maxTicketMinor);
    }

    /** Visits price levels, best first: the L2 depth. */
    @FunctionalInterface
    public interface LevelVisitor {
        void level(int priceBps, long quantityMinor, int orders);
    }

    private static final int NIL = -1;

    private final int maxBps;
    // order slots
    private final long[] id, qty, ticket;
    private final int[] owner, price, next, prev;
    private final byte[] side;
    private int free; // head of the free-slot list (linked through next)
    private int live;
    // price levels, per side: FIFO head/tail and totals
    private final int[][] head = new int[2][], tail = new int[2][], count = new int[2][];
    private final long[][] total = new long[2][];
    private int bestOffer, bestIntent; // NIL when that side is empty
    // order id -> slot
    private final long[] keys;
    private final int[] vals;
    private final int mask;
    private long fills;

    /**
     * @param capacity the most orders resting at once (both sides)
     * @param maxBps   the highest yield a price may name, in basis points (e.g. 10,000 = 100%)
     */
    public OrderBook(int capacity, int maxBps) {
        if (capacity < 1 || maxBps < 1) throw new IllegalArgumentException("capacity and maxBps must be positive");
        this.maxBps = maxBps;
        id = new long[capacity];
        qty = new long[capacity];
        ticket = new long[capacity];
        owner = new int[capacity];
        price = new int[capacity];
        next = new int[capacity];
        prev = new int[capacity];
        side = new byte[capacity];
        for (int i = 0; i < capacity; i++) next[i] = i + 1 < capacity ? i + 1 : NIL;
        free = 0;
        for (int s = 0; s < 2; s++) {
            head[s] = new int[maxBps + 1];
            tail[s] = new int[maxBps + 1];
            count[s] = new int[maxBps + 1];
            total[s] = new long[maxBps + 1];
            java.util.Arrays.fill(head[s], NIL);
            java.util.Arrays.fill(tail[s], NIL);
        }
        bestOffer = bestIntent = NIL;
        int tableSize = Integer.highestOneBit(Math.max(4, capacity * 2 - 1)) << 1;
        keys = new long[tableSize];
        vals = new int[tableSize];
        java.util.Arrays.fill(vals, NIL);
        mask = tableSize - 1;
    }

    /**
     * A partner's standing liquidity: crosses resting intents at or above {@code priceBps} (highest first, oldest
     * first, each filled whole at its own price while capacity lasts), then rests what is left.
     *
     * @param maxTicketMinor the largest single purchase it takes; 0 = up to its capacity
     */
    public void offer(long orderId, int partner, int priceBps, long capacityMinor, long maxTicketMinor, Listener l) {
        if (!admit(orderId, priceBps, capacityMinor, l)) return;
        if (maxTicketMinor < 0) { l.onRejected(orderId, Reject.BAD_QUANTITY); return; }
        long cap = maxTicketMinor == 0 ? Long.MAX_VALUE : maxTicketMinor;
        long remaining = capacityMinor;
        for (int p = bestIntent; p != NIL && p >= priceBps && remaining > 0; p = lowerIntentLevel(p - 1)) {
            int o = head[INTENT][p];
            while (o != NIL && remaining > 0) {
                int nx = next[o];
                long a = qty[o];
                if (a <= remaining && a <= cap) {
                    remaining -= a;
                    fills++;
                    long intent = id[o];
                    int buyer = owner[o];
                    unlink(o);
                    l.onFill(intent, buyer, orderId, partner, p, a, remaining);
                    l.onDone(intent, INTENT, Reason.FILLED);
                }
                o = nx;   // an intent too large for this offer stays; the next one may fit
            }
        }
        if (remaining == 0) { l.onDone(orderId, OFFER, Reason.CAPACITY_SPENT); return; }
        if (!rest(orderId, OFFER, partner, priceBps, remaining, maxTicketMinor)) { l.onRejected(orderId, Reject.BOOK_FULL); return; }
        l.onRested(orderId, OFFER, priceBps, remaining);
    }

    /**
     * A buyer's intent: taken whole by the best resting offer at or under {@code maxPriceBps} that can fund it (lowest
     * yield first, oldest first) at that offer's price; otherwise it rests, or is cancelled when immediate-or-cancel.
     */
    public void intent(long orderId, int buyer, int maxPriceBps, long amountMinor, boolean immediateOrCancel, Listener l) {
        if (!admit(orderId, maxPriceBps, amountMinor, l)) return;
        for (int p = bestOffer; p != NIL && p <= maxPriceBps; p = higherOfferLevel(p + 1)) {
            for (int o = head[OFFER][p]; o != NIL; o = next[o]) {
                if (qty[o] < amountMinor || (ticket[o] != 0 && ticket[o] < amountMinor)) continue;
                long offerId = id[o];
                int partner = owner[o];
                qty[o] -= amountMinor;
                total[OFFER][p] -= amountMinor;
                long left = qty[o];
                fills++;
                if (left == 0) unlink(o);
                l.onFill(orderId, buyer, offerId, partner, p, amountMinor, left);
                if (left == 0) l.onDone(offerId, OFFER, Reason.CAPACITY_SPENT);
                l.onDone(orderId, INTENT, Reason.FILLED);
                return;
            }
        }
        if (immediateOrCancel) { l.onDone(orderId, INTENT, Reason.UNFILLED_IOC); return; }
        if (!rest(orderId, INTENT, buyer, maxPriceBps, amountMinor, 0)) { l.onRejected(orderId, Reject.BOOK_FULL); return; }
        l.onRested(orderId, INTENT, maxPriceBps, amountMinor);
    }

    /** Cancels a resting order (either side). */
    public void cancel(long orderId, Listener l) {
        int o = find(orderId);
        if (o == NIL) { l.onRejected(orderId, Reject.UNKNOWN_ORDER); return; }
        byte s = side[o];
        unlink(o);
        l.onDone(orderId, s, Reason.CANCELLED);
    }

    /**
     * Restores a resting order from a snapshot (no matching): called in {@link #forEachOrder} order, it rebuilds the
     * same book with the same priorities.
     */
    public void restore(long orderId, byte s, int ownerRef, int priceBps, long quantityMinor, long maxTicketMinor) {
        if (find(orderId) != NIL || priceBps < 0 || priceBps > maxBps || quantityMinor <= 0
                || !rest(orderId, s, ownerRef, priceBps, quantityMinor, maxTicketMinor)) {
            throw new IllegalStateException("snapshot order " + orderId + " does not fit");
        }
    }

    public void forEachOrder(OrderVisitor v) {
        for (int p = bestOffer; p != NIL; p = higherOfferLevel(p + 1)) {
            for (int o = head[OFFER][p]; o != NIL; o = next[o]) v.order(id[o], OFFER, owner[o], p, qty[o], ticket[o]);
        }
        for (int p = bestIntent; p != NIL; p = lowerIntentLevel(p - 1)) {
            for (int o = head[INTENT][p]; o != NIL; o = next[o]) v.order(id[o], INTENT, owner[o], p, qty[o], ticket[o]);
        }
    }

    /** The best {@code levels} price levels of one side, best first. */
    public void depth(byte s, int levels, LevelVisitor v) {
        int n = 0;
        if (s == OFFER) {
            for (int p = bestOffer; p != NIL && n < levels; p = higherOfferLevel(p + 1), n++) v.level(p, total[OFFER][p], count[OFFER][p]);
        } else {
            for (int p = bestIntent; p != NIL && n < levels; p = lowerIntentLevel(p - 1), n++) v.level(p, total[INTENT][p], count[INTENT][p]);
        }
    }

    /** The lowest resting offer's yield, or -1. */
    public int bestOfferBps() { return bestOffer; }

    /** The highest resting intent's yield, or -1. */
    public int bestIntentBps() { return bestIntent; }

    /** Resting orders, both sides. */
    public int size() { return live; }

    /** Trades since the book was made. */
    public long fills() { return fills; }

    /** A resting order's remaining quantity, or -1 when it is not in the book. */
    public long remaining(long orderId) {
        int o = find(orderId);
        return o == NIL ? -1 : qty[o];
    }

    public int maxBps() { return maxBps; }

    // --- internals ---

    private boolean admit(long orderId, int priceBps, long quantity, Listener l) {
        if (priceBps < 0 || priceBps > maxBps) { l.onRejected(orderId, Reject.BAD_PRICE); return false; }
        if (quantity <= 0) { l.onRejected(orderId, Reject.BAD_QUANTITY); return false; }
        if (find(orderId) != NIL) { l.onRejected(orderId, Reject.DUPLICATE_ID); return false; }
        return true;
    }

    private boolean rest(long orderId, byte s, int ownerRef, int p, long quantity, long maxTicket) {
        if (free == NIL) return false;
        int o = free;
        free = next[o];
        id[o] = orderId;
        side[o] = s;
        owner[o] = ownerRef;
        price[o] = p;
        qty[o] = quantity;
        ticket[o] = maxTicket;
        next[o] = NIL;
        prev[o] = tail[s][p];
        if (tail[s][p] == NIL) head[s][p] = o; else next[tail[s][p]] = o;
        tail[s][p] = o;
        count[s][p]++;
        total[s][p] += quantity;
        if (s == OFFER) { if (bestOffer == NIL || p < bestOffer) bestOffer = p; }
        else if (bestIntent == NIL || p > bestIntent) bestIntent = p;
        put(orderId, o);
        live++;
        return true;
    }

    private void unlink(int o) {
        byte s = side[o];
        int p = price[o];
        if (prev[o] == NIL) head[s][p] = next[o]; else next[prev[o]] = next[o];
        if (next[o] == NIL) tail[s][p] = prev[o]; else prev[next[o]] = prev[o];
        count[s][p]--;
        total[s][p] -= qty[o];
        if (head[s][p] == NIL) {
            if (s == OFFER && p == bestOffer) bestOffer = higherOfferLevel(p + 1);
            else if (s == INTENT && p == bestIntent) bestIntent = lowerIntentLevel(p - 1);
        }
        remove(id[o]);
        next[o] = free;
        free = o;
        live--;
    }

    private int higherOfferLevel(int from) {
        for (int p = from; p <= maxBps; p++) if (head[OFFER][p] != NIL) return p;
        return NIL;
    }

    private int lowerIntentLevel(int from) {
        for (int p = from; p >= 0; p--) if (head[INTENT][p] != NIL) return p;
        return NIL;
    }

    private int slotOf(long key) {
        long h = key * 0x9E3779B97F4A7C15L;
        return (int) (h ^ (h >>> 32)) & mask;
    }

    private int find(long key) {
        for (int i = slotOf(key); vals[i] != NIL; i = (i + 1) & mask) if (keys[i] == key) return vals[i];
        return NIL;
    }

    private void put(long key, int v) {
        int i = slotOf(key);
        while (vals[i] != NIL) i = (i + 1) & mask;
        keys[i] = key;
        vals[i] = v;
    }

    /** Linear probing with backward-shift deletion: no tombstones, so lookups never degrade. */
    private void remove(long key) {
        int i = slotOf(key);
        while (vals[i] != NIL && keys[i] != key) i = (i + 1) & mask;
        if (vals[i] == NIL) return;
        int gap = i;
        for (int j = (gap + 1) & mask; vals[j] != NIL; j = (j + 1) & mask) {
            int home = slotOf(keys[j]);
            // move j back into the gap unless its home lies cyclically in (gap, j]
            boolean stays = gap <= j ? (home > gap && home <= j) : (home > gap || home <= j);
            if (!stays) {
                keys[gap] = keys[j];
                vals[gap] = vals[j];
                gap = j;
            }
        }
        vals[gap] = NIL;
    }
}
