package dev.difme.core.cmd.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.difme.core.common.Uuid7;
import dev.difme.grpc.payments.v1.SubmitPaymentRequest;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PaymentGrpcServiceTest {
    /** The key becomes the payment's id, and its time is read from it: no other kind of UUID will do. */
    @Test
    void theKeyMustBeAUuid7() {
        for (String key : new String[] {"", "x", UUID.randomUUID().toString()}) {
            var r = SubmitPaymentRequest.newBuilder().setIdempotencyKey(key).build();
            assertEquals("idempotency_key must be UUIDv7", assertThrows(IllegalArgumentException.class, () -> PaymentGrpcService.command(r)).getMessage());
        }
        var noAccount = SubmitPaymentRequest.newBuilder().setIdempotencyKey(Uuid7.of(java.time.Instant.EPOCH, new java.util.Random(1)).toString()).setDebitAccountId("x").build();
        assertThrows(IllegalArgumentException.class, () -> PaymentGrpcService.command(noAccount));
    }
}
