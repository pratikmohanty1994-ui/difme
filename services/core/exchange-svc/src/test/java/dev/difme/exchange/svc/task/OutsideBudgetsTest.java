package dev.difme.exchange.svc.task;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class OutsideBudgetsTest {
    static final long LAST_DAY = Instant.parse("2027-03-31T23:59:59Z").toEpochMilli();
    final OutsideBudgets b = new OutsideBudgets(List.of("shopbot=100000:INR:2027-03-31", " other-bot=5:USD:2027-01-01"));

    static int status(Runnable r) { return assertThrows(TaskMarket.Refused.class, r::run).status; }

    @Test
    void aBudgetIsATotalInOneCurrencyUntilADay() {
        assertDoesNotThrow(() -> b.require("shopbot", 40_000, "INR", 60_000, LAST_DAY));
        assertEquals(409, status(() -> b.require("shopbot", 40_001, "INR", 60_000, LAST_DAY)));
        assertEquals(409, status(() -> b.require("shopbot", 1, "INR", 150_000, LAST_DAY)), "a budget that was lowered");
        assertEquals(403, status(() -> b.require("shopbot", 1, "USD", 0, LAST_DAY)));
        assertEquals(403, status(() -> b.require("shopbot", 1, "INR", 0, LAST_DAY + 1_000)));
        assertEquals(403, status(() -> b.require("stranger", 1, "INR", 0, LAST_DAY)));
    }

    @Test
    void whatATaskTakesFromIt() {
        long[] used = {0, 900, 900, 600, 0, 0};
        for (TaskMarket.State s : TaskMarket.State.values()) {
            assertEquals(used[s.ordinal()], OutsideBudgets.used(new TaskMarket.View("t", s, "d", "p", 600L, 900, 100,
                    s == TaskMarket.State.COMPLETED ? 600 : 0, 0, 0, null, 0, null, List.of())), s.toString());
        }
    }

    @Test
    void aWrongEntryStopsTheStart() {
        for (String bad : List.of("shopbot", "shopbot=0:INR:2027-01-01", "shopbot=1:inr:2027-01-01", "shopbot=1:INR:2027-02-30", "Shop=1:INR:2027-01-01", "shopbot=-1:INR:2027-01-01"))
            assertThrows(IllegalArgumentException.class, () -> new OutsideBudgets(List.of(bad)), bad);
        assertThrows(IllegalArgumentException.class, () -> new OutsideBudgets(List.of("shopbot=1:INR:2027-01-01", "shopbot=2:INR:2027-01-01")));
    }
}
