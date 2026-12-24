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
    void anEmptyAccountIsClosed() {
        assertTrue(core("{\"status\":{\"closed\":false},\"summary\":{\"accountBalance\":0.000000}}").close("7", "why"));
        assertEquals(List.of("GET savingsaccounts/7", "POST savingsaccounts/7?command=unblock", "POST savingsaccounts/7?command=close"), calls);
    }

    @Test
    void oneWithMoneyIsBlockedInstead() {
        assertFalse(core("{\"status\":{\"closed\":false},\"summary\":{\"accountBalance\":0.01}}").close("7", "why"));
        assertEquals(List.of("GET savingsaccounts/7", "POST savingsaccounts/7?command=block"), calls);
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
