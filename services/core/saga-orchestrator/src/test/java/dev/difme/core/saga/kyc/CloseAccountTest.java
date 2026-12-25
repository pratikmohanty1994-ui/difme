package dev.difme.core.saga.kyc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Closing a capped account in the core: never with money in it, and never left usable when it fails. */
class CloseAccountTest {
    private final List<String> calls = new ArrayList<>();
    private boolean refuses;

    private KycActivitiesImpl core(String account) {
        return new KycActivitiesImpl((method, path, body) -> {
            calls.add(method + " " + path);
            if (refuses && path.endsWith("command=close")) throw new IOException("HTTP 500");
            return new ObjectMapper().readTree(method.equals("GET") ? account : "{}");
        }, "http://vc.invalid", "p", e -> {});
    }

    @Test
    void theBooksCountEveryCreditOfTheFinancialYear() {
        String fy = KycPolicy.financialYear(System.currentTimeMillis());
        int y = Integer.parseInt(fy.substring(0, 4));
        String t = "{\"transactionType\":{\"%s\":true},\"amount\":%s,\"date\":[%d,%d,%d],\"reversed\":%b}";
        String txns = String.join(",", String.format(t, "deposit", "1000.50", y, 4, 1, false), String.format(t, "interestPosting", "2.255", y, 4, 2, false),
                String.format(t, "deposit", "70", y, 3, 31, false), String.format(t, "deposit", "80", y, 4, 3, true), String.format(t, "withdrawal", "90", y, 4, 3, false));
        assertEquals(new dev.difme.core.common.process.KycActivities.Ledger(912_75L, 1002_76L, fy),
                core("{\"summary\":{\"accountBalance\":912.75},\"transactions\":[" + txns + "]}").ledger("7"));
        assertEquals(List.of("GET savingsaccounts/7?associations=transactions"), calls);
        assertThrows(IllegalStateException.class, () -> core("{}").ledger("7"));
    }

    @Test
    void anEmptyAccountIsClosed() {
        assertTrue(core("{\"status\":{\"closed\":false},\"summary\":{\"accountBalance\":0.000000}}").close("7", "why"));
        assertEquals(List.of("GET savingsaccounts/7", "POST savingsaccounts/7?command=unblock", "POST savingsaccounts/7?command=close"), calls);
    }

    @Test
    void oneWithMoneyIsBlockedInstead() {
        assertFalse(core("{\"status\":{\"closed\":false},\"summary\":{\"accountBalance\":0.01}}").close("7", "why"));
        assertEquals(List.of("GET savingsaccounts/7", "POST savingsaccounts/7?command=block"), calls);
    }

    /** The core answers 403 both to a repeated block and to a user who may not block at all: only the first is a success. */
    @Test
    void aRefusedFreezeCountsOnlyWhenTheAccountIsFrozen() {
        for (boolean blocked : new boolean[] {true, false}) {
            var core = new KycActivitiesImpl((method, path, body) -> {
                if (method.equals("POST")) throw new IOException("POST " + path + ": HTTP 403");
                return new ObjectMapper().readTree("{\"subStatus\":{\"block\":" + blocked + "}}");
            }, "http://vc.invalid", "p", e -> {});
            if (blocked) {
                core.freeze("7", "limit");
                assertThrows(IllegalStateException.class, () -> core.release("7"));
            } else {
                core.release("7");
                assertThrows(IllegalStateException.class, () -> core.freeze("7", "limit"));
            }
        }
    }

    @Test
    void aClosedOneIsLeftAlone() {
        assertTrue(core("{\"status\":{\"closed\":true}}").close("7", "why"));
        assertEquals(1, calls.size());
    }

    @Test
    void anUnknownBalanceOrAFailedClosingIsRetriedAndLeavesNothingUsable() {
        assertThrows(IllegalStateException.class, () -> core("{\"status\":{\"closed\":false}}").close("7", "why"));
        assertEquals(1, calls.size());
        refuses = true;
        assertThrows(IllegalStateException.class, () -> core("{\"status\":{\"closed\":false},\"summary\":{\"accountBalance\":0}}").close("7", "why"));
        assertEquals("POST savingsaccounts/7?command=block", calls.getLast());
    }
}
