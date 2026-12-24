package dev.difme.exchange.svc;

import dev.difme.exchange.kernel.OrderBook;
import dev.difme.exchange.matching.ClusterIntake;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * The exchange's side of the CLOB (ADR-018): partners' standing offers and buyers' intents into each pack's
 * {@link OrderBook}, and what the book does back into the exchange. With the in-process transports the book lives
 * here (one per pack, one writer at a time under the pack's lock); with the cluster transport it lives in the clustered
 * engine (PlaceOrder / CancelOrder through the Raft log, BookEvent back on the egress), and this class only sends and
 * listens. Either way the same handler applies the events, so both modes behave alike.
 *
 * <p>Every client of the cluster gets every event; this instance acts only on its own orders. A fill of its intent
 * becomes an award ({@link Fills#filled}), executed like an auction's; an intent that does not fill (immediate-or-cancel,
 * or cancelled) ends with no match. An event may repeat after a CatchUp: an order already finished is not acted on twice.
 *
 * <p>The cluster's ingress can take an order that then never reaches the log (its leader failed, or every member restarted
 * and this client hadn't noticed yet). The book answers every order it has, so one it said nothing about by the deadline is
 * {@code LOST} ({@link LostOpens}, as for auctions): an intent ends with no match, and the buyer may ask again.
 */
public final class ClobDesk {
    /** Into the exchange: a filled or unfilled intent of this instance. */
    interface Fills {
        void filled(String pack, long intentId, long offerId, int partnerNode, Long mandateId, int priceBps, long amountMinor);

        void unfilled(String pack, long intentId, String reason);
    }

    /** The clustered engine's book, as far as this class needs it; false is back pressure. */
    interface Engine {
        boolean place(long orderId, int side, int owner, int priceBps, long quantityMinor, long maxTicketMinor, boolean immediateOrCancel);

        boolean cancel(long orderId);
    }

    /** One of this instance's orders as the book last reported it. */
    public record Order(long orderId, String pack, String side, int owner, int priceBps, long quantityMinor, long remainingMinor,
                 long maxTicketMinor, Long mandateId, boolean immediateOrCancel, String state) {
        Order with(long remaining, String state) {
            return new Order(orderId, pack, side, owner, priceBps, quantityMinor, remaining, maxTicketMinor, mandateId, immediateOrCancel, state);
        }
    }

    private final Fills fills;
    private final int orders, maxBps;
    private final Map<String, OrderBook> local = new ConcurrentHashMap<>();
    private final Map<String, Engine> remote = new ConcurrentHashMap<>();
    private final Map<String, Handler> handlers = new ConcurrentHashMap<>();
    private final Map<Long, Order> mine = new ConcurrentHashMap<>();
    /** Orders are journaled: they rest in the clustered engine across this instance's restart, and what becomes of them must
     *  still find the mandate that pays and the buyer's intent (an offer known only in memory filled with no mandate). */
    private volatile java.util.function.Consumer<Order> journal = o -> { };

    private final LostOpens unanswered;      // orders sent to the clustered engine
    private final LongSupplier clock;

    /** {@code lostAfterMs}: how long the clustered engine may take to say something about an order. */
    ClobDesk(Fills fills, int orders, int maxBps, long lostAfterMs, LongSupplier clock) {
        this.fills = fills;
        this.unanswered = new LostOpens(lostAfterMs);
        this.clock = clock;
        this.orders = orders;
        this.maxBps = maxBps;
    }

    void journal(java.util.function.Consumer<Order> j) { journal = j; }

    /** At start: an order of this instance from the journal (finished ones are kept for lookups, not acted on). */
    void restore(Order o) { mine.put(o.orderId(), o); }

    private void put(Order o) {
        mine.put(o.orderId(), o);
        // an immediate-or-cancel intent into a book in this process is over before anyone could restart
        if (!(o.immediateOrCancel() && local.containsKey(o.pack()))) journal.accept(o);
    }

    /**
     * At start, once the exchange can award: the restored orders of the books in this process rest again, oldest first, so
     * each keeps its place. The clustered engine keeps its own.
     */
    void reopen() {
        local.forEach((pack, b) -> mine.values().stream().filter(o -> o.pack().equals(pack) && live(o))
                .sorted(Comparator.comparingLong(Order::orderId)).toList().forEach(o -> {
                    synchronized (b) {
                        if ("OFFER".equals(o.side())) b.offer(o.orderId(), o.owner(), o.priceBps(), o.remainingMinor(), o.maxTicketMinor(), handlers.get(pack));
                        else b.intent(o.orderId(), o.owner(), o.priceBps(), o.remainingMinor(), o.immediateOrCancel(), handlers.get(pack));
                    }
                }));
    }

    /** This instance's live offers drawn on a mandate. */
    List<Order> offersOf(long mandateId) {
        List<Order> out = new ArrayList<>();
        for (Order o : mine.values()) if ("OFFER".equals(o.side()) && live(o) && Long.valueOf(mandateId).equals(o.mandateId())) out.add(o);
        return out;
    }

    int maxBps() { return maxBps; }

    void inProcess(String pack) {
        local.put(pack, new OrderBook(orders, maxBps));
        handlers.put(pack, new Handler(pack));
    }

    void clustered(String pack, ClusterIntake intake) {
        clustered(pack, new Engine() {
            @Override
            public boolean place(long orderId, int side, int owner, int priceBps, long quantityMinor, long maxTicketMinor, boolean immediateOrCancel) {
                return intake.place(orderId, side, owner, priceBps, quantityMinor, maxTicketMinor, immediateOrCancel);
            }

            @Override
            public boolean cancel(long orderId) {
                return intake.cancelOrder(orderId);
            }
        });
    }

    void clustered(String pack, Engine engine) {
        remote.put(pack, engine);
        handlers.put(pack, new Handler(pack));
        // sent before a restart of this instance: the CatchUp at start brings the engine's answer, if it has the order
        for (Order o : mine.values()) if (o.pack().equals(pack) && pending(o)) unanswered.track(o.orderId(), clock.getAsLong());
    }

    /**
     * Ends the orders the clustered engine never answered; returns how many. On the thread that applies its events, so an
     * order's loss and its real outcome are never applied at once. The cancel is for one that reaches the book after all.
     */
    int endLost(long nowMs) {
        int[] ended = {0};
        unanswered.due(nowMs, id -> {
            Order o = mine.get(id);
            if (o == null || !pending(o)) return;
            put(o.with(0, "LOST"));
            remote.get(o.pack()).cancel(id);
            if ("INTENT".equals(o.side())) fills.unfilled(o.pack(), id, "LOST");
            ended[0]++;
        });
        return ended[0];
    }

    boolean knows(String pack) { return handlers.containsKey(pack); }

    /** A partner's standing liquidity (owner = its node). False: back pressure (cluster) or unknown pack. */
    boolean offer(String pack, long orderId, int node, int priceBps, long capacityMinor, long maxTicketMinor, Long mandateId) {
        Handler h = handlers.get(pack);
        if (h == null) return false;
        put(new Order(orderId, pack, "OFFER", node, priceBps, capacityMinor, capacityMinor, maxTicketMinor, mandateId, false, "PENDING"));
        OrderBook b = local.get(pack);
        if (b != null) {
            synchronized (b) { b.offer(orderId, node, priceBps, capacityMinor, maxTicketMinor, h); }
            return true;
        }
        unanswered.track(orderId, clock.getAsLong());
        if (remote.get(pack).place(orderId, OrderBook.OFFER, node, priceBps, capacityMinor, maxTicketMinor, false)) return true;
        unanswered.forget(orderId);
        put(mine.get(orderId).with(0, "NOT_PLACED"));          // journaled as finished, so a restart doesn't revive it
        return false;
    }

    /** A buyer's intent for principal {@code amountMinor} at no more than {@code maxPriceBps}. */
    boolean intent(String pack, long orderId, int maxPriceBps, long amountMinor, boolean immediateOrCancel) {
        Handler h = handlers.get(pack);
        if (h == null) return false;
        put(new Order(orderId, pack, "INTENT", 0, maxPriceBps, amountMinor, amountMinor, 0, null, immediateOrCancel, "PENDING"));
        OrderBook b = local.get(pack);
        if (b != null) {
            synchronized (b) { b.intent(orderId, 0, maxPriceBps, amountMinor, immediateOrCancel, h); }
            return true;
        }
        unanswered.track(orderId, clock.getAsLong());
        if (remote.get(pack).place(orderId, OrderBook.INTENT, 0, maxPriceBps, amountMinor, 0, immediateOrCancel)) return true;
        unanswered.forget(orderId);
        put(mine.get(orderId).with(0, "NOT_PLACED"));
        mine.remove(orderId);
        return false;
    }

    /** Cancels one of this instance's resting orders; false when it is not resting here (or back pressure). */
    boolean cancel(String pack, long orderId) {
        Order o = mine.get(orderId);
        if (o == null || !o.pack().equals(pack) || !live(o)) return false;
        OrderBook b = local.get(pack);
        if (b != null) {
            synchronized (b) { b.cancel(orderId, handlers.get(pack)); }
            return true;
        }
        return remote.get(pack).cancel(orderId);
    }

    Order order(long orderId) { return mine.get(orderId); }

    /** This instance's live orders of a pack, best first per side. */
    List<Order> resting(String pack) {
        List<Order> out = new ArrayList<>();
        for (Order o : mine.values()) if (o.pack().equals(pack) && live(o)) out.add(o);
        out.sort(Comparator.comparing(Order::side).thenComparing((Order o) -> "OFFER".equals(o.side()) ? o.priceBps() : -o.priceBps())
                .thenComparingLong(Order::orderId));
        return out;
    }

    /** L2 depth of a pack: per side, price → total and count, best first (the whole book in-process; this instance's orders over the cluster). */
    Map<String, Object> depth(String pack) {
        Map<String, Object> out = new LinkedHashMap<>();
        OrderBook b = local.get(pack);
        if (b != null) {
            List<Map<String, Object>> offers = new ArrayList<>(), intents = new ArrayList<>();
            synchronized (b) {
                b.depth(OrderBook.OFFER, 20, (p, q, n) -> offers.add(Map.of("yieldBps", p, "quantityMinor", q, "orders", n)));
                b.depth(OrderBook.INTENT, 20, (p, q, n) -> intents.add(Map.of("yieldBps", p, "quantityMinor", q, "orders", n)));
            }
            out.put("offers", offers);
            out.put("intents", intents);
            out.put("scope", "book");
            return out;
        }
        TreeMap<Integer, long[]> offers = new TreeMap<>(), intents = new TreeMap<>(Comparator.reverseOrder());
        for (Order o : resting(pack)) {
            long[] lv = ("OFFER".equals(o.side()) ? offers : intents).computeIfAbsent(o.priceBps(), k -> new long[2]);
            lv[0] += o.remainingMinor();
            lv[1]++;
        }
        out.put("offers", offers.entrySet().stream().limit(20).map(e -> Map.of("yieldBps", e.getKey(), "quantityMinor", e.getValue()[0], "orders", e.getValue()[1])).toList());
        out.put("intents", intents.entrySet().stream().limit(20).map(e -> Map.of("yieldBps", e.getKey(), "quantityMinor", e.getValue()[0], "orders", e.getValue()[1])).toList());
        out.put("scope", "this instance's orders");
        return out;
    }

    /** The clustered engine's BookEvent (ClusterEgress), applied as the in-process book's callbacks are. */
    void onBookEvent(String pack, int kind, long orderId, int side, int owner, long counterOrderId, int counterOwner, int priceBps,
                     long quantityMinor, long remainingMinor, int reason) {
        Handler h = handlers.get(pack);
        if (h == null) return;
        unanswered.forget(orderId);
        switch (kind) {
            case 0 -> h.onFill(orderId, owner, counterOrderId, counterOwner, priceBps, quantityMinor, remainingMinor);
            case 1 -> h.onRested(orderId, (byte) side, priceBps, quantityMinor);
            case 2 -> h.onDone(orderId, (byte) side, OrderBook.Reason.values()[reason]);
            case 3 -> h.onRejected(orderId, OrderBook.Reject.values()[reason]);
            default -> { }
        }
    }

    private static boolean live(Order o) {
        return pending(o) || "RESTING".equals(o.state());
    }

    private static boolean pending(Order o) {
        return "PENDING".equals(o.state());
    }

    /** Applies the book's outcomes to this instance's orders; idempotent for a repeated event. */
    private final class Handler implements OrderBook.Listener {
        private final String pack;

        Handler(String pack) { this.pack = pack; }

        @Override
        public void onFill(long intentId, int buyer, long offerId, int partner, int priceBps, long amountMinor, long offerRemainingMinor) {
            Order offer = mine.get(offerId);
            if (offer != null && live(offer)) put(offer.with(offerRemainingMinor, offerRemainingMinor == 0 ? "SPENT" : "RESTING"));
            Order intent = mine.get(intentId);
            if (intent == null || !live(intent)) return;           // another instance's intent, or a repeat
            // the award first, then FILLED: a reader that sees FILLED must find the award (the cluster check once read
            // the auction between the two and got none)
            fills.filled(pack, intentId, offerId, partner, offer == null ? null : offer.mandateId(), priceBps, amountMinor);
            put(intent.with(0, "FILLED"));
        }

        @Override
        public void onRested(long orderId, byte side, int priceBps, long quantityMinor) {
            Order o = mine.get(orderId);
            if (o != null && "PENDING".equals(o.state())) put(o.with(quantityMinor, "RESTING"));
        }

        @Override
        public void onDone(long orderId, byte side, OrderBook.Reason reason) {
            Order o = mine.get(orderId);
            if (o == null || !live(o)) return;
            switch (reason) {
                case FILLED -> { }                                   // the fill already moved it
                case CAPACITY_SPENT -> put(o.with(0, "SPENT"));
                case CANCELLED, UNFILLED_IOC -> {
                    put(o.with(o.remainingMinor(), reason.name()));
                    if (side == OrderBook.INTENT) fills.unfilled(pack, orderId, reason.name());
                }
            }
        }

        @Override
        public void onRejected(long orderId, OrderBook.Reject reject) {
            Order o = mine.get(orderId);
            if (o == null || !live(o)) return;
            put(o.with(o.remainingMinor(), "REJECTED_" + reject.name()));
            if ("INTENT".equals(o.side())) fills.unfilled(pack, orderId, "REJECTED_" + reject.name());
        }
    }
}
