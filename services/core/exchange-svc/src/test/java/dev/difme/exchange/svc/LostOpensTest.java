package dev.difme.exchange.svc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class LostOpensTest {
    @Test
    void onlyAuctionsPastCloseTimePlusGraceAreLostAndEachOnce() {
        LostOpens l = new LostOpens(60_000);
        l.track(1, 1_000);
        l.track(2, 5_000);
        l.track(3, 1_000);
        l.forget(3);                                  // closed by the engine
        List<Long> lost = new ArrayList<>();
        assertEquals(0, l.due(60_999, lost::add), "not before close time + grace");
        assertEquals(1, l.due(61_000, lost::add));
        assertEquals(0, l.due(61_000, lost::add), "once");
        assertEquals(1, l.due(Long.MAX_VALUE, lost::add));
        assertEquals(List.of(1L, 2L), lost);
        assertEquals(0, l.tracked());
    }

    @Test
    void reTrackingMovesTheDeadline() {
        LostOpens l = new LostOpens(10);
        l.track(7, 0);
        l.track(7, 100);
        List<Long> lost = new ArrayList<>();
        assertEquals(0, l.due(50, lost::add));
        assertEquals(1, l.due(110, lost::add));
    }

    @Test
    void graceMustBePositive() {
        assertThrows(IllegalArgumentException.class, () -> new LostOpens(0));
    }
}
