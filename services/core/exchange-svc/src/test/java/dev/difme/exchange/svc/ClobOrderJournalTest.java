package dev.difme.exchange.svc;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
}
