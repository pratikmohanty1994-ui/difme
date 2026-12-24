package dev.difme.exchange.svc;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** A journaled CLOB offer reads back whole: after a restart its fills still name the mandate that pays for them. */
class ClobOrderJournalTest {
    @Test
    void offerRoundTripsThroughTheStateJson() throws Exception {
        var o = new ClobDesk.Order(42, "fr01-buy", "OFFER", 1_000_002, 600, 4_000_000, 2_400_000, 2_000_000, 7L, false, "RESTING");
        var back = StateStore.JSON.treeToValue(StateStore.JSON.valueToTree(o), ClobDesk.Order.class);
        assertEquals(o, back);
        assertEquals(7L, back.mandateId());
    }

    /** A buyer's resting intent keeps what its award needs: the price terms, the exchange's facts and its evidence. */
    @Test
    void aRestingIntentRoundTripsWithItsContext() throws Exception {
        var chain = new dev.difme.exchange.kernel.EvidenceChain("auction-43", dev.difme.exchange.kernel.EvidenceChain.Kind.B);
        chain.append(dev.difme.exchange.kernel.EvidenceChain.Type.intent, dev.difme.exchange.kernel.EvidenceChain.Signal.Deterministic, Map.of("auctionId", 43));
        var b = new Exchange.BookIntent(new ClobDesk.Order(43, "fr01-buy", "INTENT", 0, 900, 1_600_000, 1_600_000, 0, null, false, "RESTING"),
                new Exchange.Terms(2_000_000, 2_000, 10_000), new Exchange.Context(1_600_000, 389_999, Map.of("riskScore", 900, "offerSanctioned", true)),
                new Exchange.ChainRecord(43, chain.id(), chain.kind(), chain.artifacts(), chain.seal()));
        assertEquals(b, StateStore.JSON.treeToValue(StateStore.JSON.valueToTree(b), Exchange.BookIntent.class));
    }

    /** The book in this process is rebuilt from the journal: what rested rests again in its old order, what is over stays over. */
    @Test
    void theInProcessBookReopensAsItWas() {
        Map<Long, ClobDesk.Order> journal = new HashMap<>();
        List<String> fills = new ArrayList<>();
        ClobDesk before = desk(fills);
        before.journal(o -> journal.put(o.orderId(), o));
        before.inProcess("p");
        before.offer("p", 1, 11, 500, 3_000_000, 2_000_000, 7L);
        before.offer("p", 2, 12, 500, 3_000_000, 2_000_000, 8L);
        before.offer("p", 3, 13, 400, 3_000_000, 2_000_000, 9L);
        before.cancel("p", 3);
        before.intent("p", 4, 600, 1_000_000, true);                     // takes 1,000,000 of offer 1
        before.intent("p", 5, 300, 1_500_000, false);                    // rests under every offer
        before.intent("p", 6, 100, 1_500_000, true);                     // finds nothing, and leaves nothing behind
        assertEquals(List.of("4 by 1"), fills);
        assertEquals(java.util.Set.of(1L, 2L, 3L, 5L), journal.keySet());

        ClobDesk after = desk(fills);
        after.journal(o -> journal.put(o.orderId(), o));
        journal.values().stream().toList().forEach(after::restore);
        after.inProcess("p");
        after.reopen();
        assertEquals(before.depth("p"), after.depth("p"));
        after.intent("p", 7, 600, 2_000_000, true);                      // offer 1 is still first, with what it had left
        after.offer("p", 8, 14, 300, 1_500_000, 0, 9L);                  // meets the intent that waited
        assertEquals(List.of("4 by 1", "7 by 1", "5 by 8"), fills);
        assertEquals("FILLED", journal.get(5L).state());
        assertEquals("SPENT", journal.get(1L).state());
    }

    private static ClobDesk desk(List<String> fills) {
        return new ClobDesk(new ClobDesk.Fills() {
            @Override
            public void filled(String pack, long intentId, long offerId, int partnerNode, Long mandateId, int priceBps, long amountMinor) {
                fills.add(intentId + " by " + offerId);
            }

            @Override
            public void unfilled(String pack, long intentId, String reason) {}
        }, 16, 10_000, 1_000, System::currentTimeMillis);
    }
}
