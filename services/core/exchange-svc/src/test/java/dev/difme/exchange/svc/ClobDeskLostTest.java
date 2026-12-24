package dev.difme.exchange.svc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.difme.exchange.kernel.OrderBook;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** An order the clustered engine took but never answered (every member restarted) ends, instead of pending for good. */
class ClobDeskLostTest {
    private static final String PACK = "fr01-buy";
    private static final long GRACE = 1_000;

    private final List<String> outcomes = new ArrayList<>();
    private final List<Long> cancelled = new ArrayList<>();
    private long now = 10_000;
    private boolean accepts = true;

    private ClobDesk desk(ClobDesk.Order... journaled) {
        ClobDesk d = new ClobDesk(new ClobDesk.Fills() {
            @Override
            public void filled(String pack, long intentId, long offerId, int partnerNode, Long mandateId, int priceBps, long amountMinor) {
                outcomes.add("filled " + intentId);
            }

            @Override
            public void unfilled(String pack, long intentId, String reason) {
                outcomes.add("unfilled " + intentId + " " + reason);
            }
        }, 16, 10_000, GRACE, () -> now);
        for (ClobDesk.Order o : journaled) d.restore(o);
        d.clustered(PACK, new ClobDesk.Engine() {
            @Override
            public boolean place(long orderId, int side, int owner, int priceBps, long quantityMinor, long maxTicketMinor, boolean immediateOrCancel) {
                return accepts;
            }

            @Override
            public boolean cancel(long orderId) {
                cancelled.add(orderId);
                return true;
            }
        });
        return d;
    }

    @Test
    void anUnansweredIntentEndsOnceWithNoMatchAndALateFillIsNotActedOn() {
        ClobDesk d = desk();
        assertTrue(d.intent(PACK, 1, 900, 1_600_000, true));
        assertEquals(0, d.endLost(now + GRACE - 1));
        assertEquals("PENDING", d.order(1).state());
        assertEquals(1, d.endLost(now + GRACE));
        assertEquals("LOST", d.order(1).state());
        assertEquals(List.of(1L), cancelled);
        assertEquals(0, d.endLost(now + 10 * GRACE));
        d.onBookEvent(PACK, 0, 1, 1, 0, 9, 7, 600, 1_600_000, 0, 0);
        assertEquals(List.of("unfilled 1 LOST"), outcomes);
    }

    @Test
    void anAnsweredOrderIsNeverLost() {
        ClobDesk d = desk();
        d.offer(PACK, 2, 7, 600, 4_000_000, 2_000_000, 5L);
        d.onBookEvent(PACK, 1, 2, OrderBook.OFFER, 7, 0, 0, 600, 4_000_000, 4_000_000, 0);
        d.intent(PACK, 3, 900, 1_600_000, true);
        d.onBookEvent(PACK, 0, 3, OrderBook.INTENT, 0, 2, 7, 600, 1_600_000, 2_400_000, 0);
        assertEquals(0, d.endLost(now + 10 * GRACE));
        assertEquals("RESTING", d.order(2).state());
        assertEquals("FILLED", d.order(3).state());
        assertEquals(List.of("filled 3"), outcomes);
        assertTrue(cancelled.isEmpty());
    }

    @Test
    void anOfferLostBeforeThisInstanceRestartedIsJournaledAsLost() {
        ClobDesk d = desk(new ClobDesk.Order(4, PACK, "OFFER", 7, 600, 4_000_000, 4_000_000, 2_000_000, 5L, false, "PENDING"),
                new ClobDesk.Order(5, PACK, "OFFER", 7, 600, 4_000_000, 4_000_000, 2_000_000, 5L, false, "RESTING"));
        List<String> journal = new ArrayList<>();
        d.journal(o -> journal.add(o.orderId() + " " + o.state()));
        assertEquals(1, d.endLost(now + GRACE));
        assertEquals(List.of("4 LOST"), journal);
        assertEquals(List.of(5L), d.offersOf(5L).stream().map(ClobDesk.Order::orderId).toList());
        assertTrue(outcomes.isEmpty(), "no buyer waits on an offer");
    }

    @Test
    void aRefusedOrderIsNotWaitedFor() {
        ClobDesk d = desk();
        accepts = false;
        assertFalse(d.intent(PACK, 6, 900, 1_600_000, true));
        assertFalse(d.offer(PACK, 7, 7, 600, 4_000_000, 2_000_000, 5L));
        assertEquals(0, d.endLost(now + 10 * GRACE));
        assertEquals("NOT_PLACED", d.order(7).state());
    }
}
