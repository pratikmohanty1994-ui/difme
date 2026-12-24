package dev.difme.core.rehydration;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class RehydrationGrpcServiceTest {
    private static boolean concerns(String event, String account) {
        return RehydrationGrpcService.concerns(event.getBytes(StandardCharsets.UTF_8), account);
    }

    @Test
    void aWalletSeesItsOwnPaymentsOnly() {
        String event = "{\"paymentId\":\"p\",\"debitAccountId\":\"a\",\"creditAccountId\":\"b\"}";
        assertTrue(concerns(event, "a"));
        assertTrue(concerns(event, "b"));
        assertFalse(concerns(event, "c"));
        assertFalse(concerns(event, "p"));
    }

    @Test
    void whatNamesNoAccountGoesToNobody() {
        assertFalse(concerns("{\"paymentId\":\"p\"}", ""), "no account is not a wildcard");
        assertFalse(concerns("{\"paymentId\":\"p\"}", "a"));
        assertFalse(concerns("not json", "a"));
        assertFalse(RehydrationGrpcService.concerns(null, "a"));
    }
}
