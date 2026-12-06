package dev.difme.exchange.kernel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class OrderBookTest {
    /** Records what the book reports. */
    static final class Log implements OrderBook.Listener {
        final List<String> events = new ArrayList<>();

        @Override public void onFill(long intentId, int buyer, long offerId, int partner, int priceBps, long amountMinor, long offerRemainingMinor) {
            events.add("fill " + intentId + "<-" + offerId + " @" + priceBps + " " + amountMinor + " left " + offerRemainingMinor);
        }
        @Override public void onRested(long orderId, byte side, int priceBps, long q) { events.add("rest " + orderId + " @" + priceBps + " " + q); }
        @Override public void onDone(long orderId, byte side, OrderBook.Reason r) { events.add("done " + orderId + " " + r); }
        @Override public void onRejected(long orderId, OrderBook.Reject r) { events.add("reject " + orderId + " " + r); }

        List<String> take() {
            var copy = List.copyOf(events);
            events.clear();
            return copy;
        }
    }

    @Test
    void anIntentTakesTheCheapestOfferThatCanFundItWholeAtTheOffersYield() {
        var b = new OrderBook(64, 10_000);
        var l = new Log();
        b.offer(1, 71, 450, 10_000_000, 0, l);          // partner 71: 4.50%, 1 crore of capacity
        b.offer(2, 72, 400, 5_000_000, 0, l);           // partner 72: 4.00%, 50 lakh
        b.offer(3, 73, 400, 20_000_000, 0, l);          // partner 73: 4.00%, later than 72
        l.take();
        b.intent(10, 900, 500, 8_000_000, true, l);     // 80 lakh: 72 is too small, 73 is next in time at 4.00%
        assertEquals(List.of("fill 10<-3 @400 8000000 left 12000000", "done 10 FILLED"), l.take());
        b.intent(11, 901, 500, 4_000_000, true, l);     // fits 72, which is first in time at 4.00%
        assertEquals(List.of("fill 11<-2 @400 4000000 left 1000000", "done 11 FILLED"), l.take());
        b.intent(12, 902, 399, 1_000_000, true, l);     // nobody at 3.99% or less
        assertEquals(List.of("done 12 UNFILLED_IOC"), l.take());
        assertEquals(400, b.bestOfferBps());
        assertEquals(12_000_000, b.remaining(3));
    }

    @Test
    void anOfferCrossesRestingIntentsBestFirstAndRestsTheRest() {
        var b = new OrderBook(64, 10_000);
        var l = new Log();
        b.intent(20, 900, 300, 3_000_000, false, l);
        b.intent(21, 901, 500, 6_000_000, false, l);
        b.intent(22, 902, 500, 2_000_000, false, l);
        b.intent(23, 903, 200, 1_000_000, false, l);
        assertEquals(500, b.bestIntentBps());
        l.take();
        // 5,000,000 at 3.00%, tickets up to 5,000,000: 21 is too large (skipped, keeps its place), 22 then 20 fill
        b.offer(30, 77, 300, 5_000_000, 5_000_000, l);
        assertEquals(List.of("fill 22<-30 @500 2000000 left 3000000", "done 22 FILLED",
                "fill 20<-30 @300 3000000 left 0", "done 20 FILLED", "done 30 CAPACITY_SPENT"), l.take());
        assertEquals(500, b.bestIntentBps());
        assertEquals(6_000_000, b.remaining(21));
        b.offer(31, 78, 600, 9_000_000, 0, l);           // above every intent: rests
        assertEquals(List.of("rest 31 @600 9000000"), l.take());
        b.cancel(21, l);
        b.cancel(21, l);
        assertEquals(List.of("done 21 CANCELLED", "reject 21 UNKNOWN_ORDER"), l.take());
        assertEquals(200, b.bestIntentBps());
    }

    @Test
    void badOrdersAreRefusedAndTheBookIsBounded() {
        var b = new OrderBook(2, 1_000);
        var l = new Log();
        b.offer(1, 1, 1_001, 10, 0, l);
        b.offer(1, 1, 100, 0, 0, l);
        b.offer(1, 1, 100, 10, 0, l);
        b.offer(1, 1, 100, 10, 0, l);
        b.offer(2, 1, 100, 10, 0, l);
        b.offer(3, 1, 100, 10, 0, l);
        assertEquals(List.of("reject 1 BAD_PRICE", "reject 1 BAD_QUANTITY", "rest 1 @100 10", "reject 1 DUPLICATE_ID",
                "rest 2 @100 10", "reject 3 BOOK_FULL"), l.take());
    }

    @Test
    void aSnapshotRestoresTheSameBookWithTheSamePriorities() {
        var a = new OrderBook(256, 10_000);
        var l = new Log();
        Random r = new Random(7);
        for (int i = 0; i < 200; i++) {
            if (r.nextBoolean()) a.offer(i, i % 9, 300 + r.nextInt(50), 1_000 + r.nextInt(9_000), r.nextInt(3) * 2_000, l);
            else a.intent(i, i % 11, 300 + r.nextInt(50), 500 + r.nextInt(4_000), false, l);
        }
        var b = new OrderBook(256, 10_000);
        a.forEachOrder(b::restore);
        List<String> da = new ArrayList<>(), db = new ArrayList<>();
        a.forEachOrder((id, s, o, p, q, t) -> da.add(id + ":" + s + ":" + o + ":" + p + ":" + q + ":" + t));
        b.forEachOrder((id, s, o, p, q, t) -> db.add(id + ":" + s + ":" + o + ":" + p + ":" + q + ":" + t));
        assertEquals(da, db);
        var la = new Log();
        var lb = new Log();
        for (int i = 1_000; i < 1_100; i++) {   // the same inputs now give the same outcomes
            int p = 300 + r.nextInt(50);
            long q = 500 + r.nextInt(8_000);
            if (i % 2 == 0) { a.offer(i, 5, p, q, 0, la); b.offer(i, 5, p, q, 0, lb); }
            else { a.intent(i, 6, p, q, true, la); b.intent(i, 6, p, q, true, lb); }
        }
        assertEquals(la.events, lb.events);
    }

    /** Against a plain list model of the same rules, over many random orders and cancels. */
    @Test
    void matchesAReferenceModel() {
        record O(long id, byte side, int owner, int price, long qty, long ticket, long seq) {}
        Random r = new Random(42);
        var book = new OrderBook(32_768, 2_000);
        List<O> model = new ArrayList<>();
        long seq = 0;
        var l = new Log();
        var expected = new ArrayList<String>();
        for (long id = 1; id <= 20_000; id++) {
            int kind = r.nextInt(10);
            if (kind == 0 && !model.isEmpty()) {
                O c = model.remove(r.nextInt(model.size()));
                book.cancel(c.id(), l);
                expected.add("done " + c.id() + " CANCELLED");
                continue;
            }
            int price = 100 + r.nextInt(40);
            if (kind < 5) {   // offer
                long cap = 1_000 + r.nextInt(20_000);
                long tk = r.nextInt(3) == 0 ? 2_000 + r.nextInt(8_000) : 0;
                long remaining = cap;
                long tkCap = tk == 0 ? Long.MAX_VALUE : tk;
                var intents = model.stream().filter(o -> o.side() == OrderBook.INTENT && o.price() >= price)
                        .sorted(Comparator.comparingInt(O::price).reversed().thenComparingLong(O::seq)).toList();
                for (O in : intents) {
                    if (remaining == 0) break;
                    if (in.qty() <= remaining && in.qty() <= tkCap) {
                        remaining -= in.qty();
                        model.remove(in);
                        expected.add("fill " + in.id() + "<-" + id + " @" + in.price() + " " + in.qty() + " left " + remaining);
                        expected.add("done " + in.id() + " FILLED");
                    }
                }
                if (remaining == 0) expected.add("done " + id + " CAPACITY_SPENT");
                else if (model.size() >= 32_768) expected.add("reject " + id + " BOOK_FULL");
                else {
                    model.add(new O(id, OrderBook.OFFER, 1, price, remaining, tk, seq++));
                    expected.add("rest " + id + " @" + price + " " + remaining);
                }
                book.offer(id, 1, price, cap, tk, l);
            } else {          // intent
                long amt = 500 + r.nextInt(6_000);
                boolean ioc = r.nextBoolean();
                var match = model.stream().filter(o -> o.side() == OrderBook.OFFER && o.price() <= price && o.qty() >= amt
                                && (o.ticket() == 0 || o.ticket() >= amt))
                        .min(Comparator.comparingInt(O::price).thenComparingLong(O::seq));
                if (match.isPresent()) {
                    O m = match.get();
                    long left = m.qty() - amt;
                    int at = model.indexOf(m);
                    if (left == 0) model.remove(at); else model.set(at, new O(m.id(), m.side(), m.owner(), m.price(), left, m.ticket(), m.seq()));
                    expected.add("fill " + id + "<-" + m.id() + " @" + m.price() + " " + amt + " left " + left);
                    if (left == 0) expected.add("done " + m.id() + " CAPACITY_SPENT");
                    expected.add("done " + id + " FILLED");
                } else if (ioc) {
                    expected.add("done " + id + " UNFILLED_IOC");
                } else {
                    model.add(new O(id, OrderBook.INTENT, 2, price, amt, 0, seq++));
                    expected.add("rest " + id + " @" + price + " " + amt);
                }
                book.intent(id, 2, price, amt, ioc, l);
            }
        }
        assertEquals(expected, l.events);
        assertEquals(model.size(), book.size());
    }

    /** The hot path allocates nothing once warm. */
    @Test
    void steadyStateAllocatesNothing() {
        var book = new OrderBook(8_192, 10_000);
        OrderBook.Listener quiet = (i, b, o, p, pr, a, left) -> {};
        var mx = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        long tid = Thread.currentThread().threadId();
        Runnable round = new Runnable() {
            long id;
            @Override public void run() {
                for (int i = 0; i < 2_000; i++) {
                    long o = ++id;
                    book.offer(o, 1, 400 + (i & 31), 50_000, 0, quiet);
                    book.intent(++id, 2, 400 + (i & 15), 10_000 + (i & 7), (i & 1) == 0, quiet);
                    book.cancel(o, quiet);
                    book.cancel(id, quiet);
                }
            }
        };
        for (int w = 0; w < 50; w++) round.run();   // warm up (JIT)
        long before = mx.getThreadAllocatedBytes(tid);
        for (int w = 0; w < 50; w++) round.run();
        long allocated = mx.getThreadAllocatedBytes(tid) - before;
        assertTrue(allocated < 4_096, "allocated " + allocated + " bytes for 400,000 operations");
    }
}
