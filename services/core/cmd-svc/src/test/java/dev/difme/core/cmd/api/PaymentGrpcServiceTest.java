package dev.difme.core.cmd.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.protobuf.ByteString;
import dev.difme.core.cmd.domain.SubmitPayment;
import dev.difme.core.common.Uuid7;
import dev.difme.grpc.payments.v1.SubmitPaymentRequest;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PaymentGrpcServiceTest {
    /** The key becomes the payment's id, and its time is read from it: no other kind of UUID will do. */
    @Test
    void theKeyMustBeAUuid7() {
        for (String key : new String[] {"", "x", UUID.randomUUID().toString()}) {
            var r = SubmitPaymentRequest.newBuilder().setIdempotencyKey(key).build();
            assertEquals("idempotency_key must be UUIDv7", assertThrows(IllegalArgumentException.class, () -> PaymentGrpcService.command(r, null)).getMessage());
        }
        var noAccount = SubmitPaymentRequest.newBuilder().setIdempotencyKey(Uuid7.of(java.time.Instant.EPOCH, new java.util.Random(1)).toString()).setDebitAccountId("x").build();
        assertThrows(IllegalArgumentException.class, () -> PaymentGrpcService.command(noAccount, null));
    }

    /** The hub's verdict is about the key in the request, which counts only if it is the one the phone was linked with. */
    @Test
    void aScoreCountsOnlyFromTheLinkedKey() {
        byte[] linked = {4, 1, 2}, other = {4, 9, 9};
        var r = SubmitPaymentRequest.newBuilder().setDeviceId("phone-1").setAttested(true).setScoreModel("m").setEdgeFraudScore(0.9).setDeviceKey(ByteString.copyFrom(linked)).build();
        assertEquals(new SubmitPayment.EdgeScore("phone-1", 0.9, "m", false), PaymentGrpcService.edge(r, linked, Set.of()));
        assertEquals(true, PaymentGrpcService.edge(r, linked, Set.of("m")).mayRefuse());
        assertNull(PaymentGrpcService.edge(r, other, Set.of("m")));
        assertNull(PaymentGrpcService.edge(r, null, Set.of("m")));
        assertNull(PaymentGrpcService.edge(r.toBuilder().clearDeviceKey().build(), linked, Set.of()));
        assertNull(PaymentGrpcService.edge(r.toBuilder().setAttested(false).build(), linked, Set.of()));
        assertNull(PaymentGrpcService.edge(r.toBuilder().clearScoreModel().build(), linked, Set.of()));
    }
}
