package dev.difme.core.cmd.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;
import dev.difme.grpc.payments.v1.Money;
import dev.difme.grpc.payments.v1.RehydrateRequest;
import dev.difme.grpc.payments.v1.SubmitPaymentRequest;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The phone's own signature (edge/core/tests/payment_intent.rs writes the vector) against core's reading of it. */
class SignedIntentTest {
    static final JsonNode VECTOR = vector("payment-intent"), CATCH_UP = vector("catch-up");
    static final byte[] KEY = HexFormat.of().parseHex(VECTOR.path("publicKey").asText());

    static JsonNode vector(String name) {
        try {
            return new ObjectMapper().readTree(Path.of("../../../edge/core/tests/vectors/" + name + ".json").toFile());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static SubmitPaymentRequest payment() {
        JsonNode i = VECTOR.path("intent");
        return SubmitPaymentRequest.newBuilder().setIdempotencyKey(i.path("id").asText()).setDebitAccountId(i.path("walletId").asText())
                .setDeviceId(i.path("payer").asText()).setCreditAccountId(i.path("payee").asText())
                .setAmount(Money.newBuilder().setAmountMinor(i.path("amountMinor").asLong()).setCurrency(i.path("currency").asText()))
                .setClientTimestampMs(i.path("createdMs").asLong())
                .setIntentSignature(ByteString.copyFrom(HexFormat.of().parseHex(VECTOR.path("signature").asText()))).build();
    }

    @Test
    void theAppsSignatureHoldsForThatPaymentOnly() {
        SubmitPaymentRequest p = payment();
        assertTrue(SignedIntent.isKey(KEY));
        assertTrue(SignedIntent.verify(KEY, p));
        Money.Builder amount = p.getAmount().toBuilder();
        for (SubmitPaymentRequest changed : List.of(
                p.toBuilder().setIdempotencyKey("019b5f0c-7a10-7cc3-9f00-2a0d3f6b5e12").build(),
                p.toBuilder().setDebitAccountId("1b5e1f3a-9d2c-3c4d-8e5f-6a7b8c9d0e1f").build(),
                p.toBuilder().setDeviceId("phone-other").build(),
                p.toBuilder().setCreditAccountId("6f8b9c1d-2e3f-3a4b-9c5d-6e7f8a9b0c1d").build(),
                p.toBuilder().setAmount(amount.clone().setAmountMinor(1_234_568)).build(),
                p.toBuilder().setAmount(amount.clone().setCurrency("USD")).build(),
                p.toBuilder().setClientTimestampMs(p.getClientTimestampMs() + 1).build(),
                p.toBuilder().clearIntentSignature().build(),
                p.toBuilder().setIntentSignature(ByteString.copyFrom(new byte[64])).build()))
            assertFalse(SignedIntent.verify(KEY, changed), changed.toString());
    }

    static RehydrateRequest catchUp() {
        RehydrateRequest.Builder r = RehydrateRequest.newBuilder().setClientId(CATCH_UP.path("accountId").asText()).setDeviceId(CATCH_UP.path("deviceId").asText())
                .setClientTimestampMs(CATCH_UP.path("atMs").asLong())
                .setAutomergeChanges(ByteString.copyFrom(HexFormat.of().parseHex(CATCH_UP.path("changes").asText())))
                .setSignature(ByteString.copyFrom(HexFormat.of().parseHex(CATCH_UP.path("signature").asText())));
        r.setPosition(CATCH_UP.path("position").asLong()).setWalletHeads(ByteString.copyFrom(HexFormat.of().parseHex(CATCH_UP.path("heads").asText())));
        return r.build();
    }

    @Test
    void theAppsAnswerToAnotherPhoneHoldsForThatPhoneOnly() {
        JsonNode v = vector("phone-link");
        java.util.UUID account = java.util.UUID.fromString(v.path("accountId").asText()), request = java.util.UUID.fromString(v.path("requestId").asText()), other = java.util.UUID.randomUUID();
        String by = v.path("deviceId").asText(), device = v.path("newDeviceId").asText();
        byte[] key = HexFormat.of().parseHex(v.path("newPublicKey").asText()), signature = HexFormat.of().parseHex(v.path("signature").asText()), changed = key.clone();
        changed[9] ^= 1;
        assertTrue(SignedIntent.verify(KEY, account, by, request, device, key, true, signature));
        assertFalse(SignedIntent.verify(KEY, other, by, request, device, key, true, signature));
        assertFalse(SignedIntent.verify(KEY, account, "phone-other", request, device, key, true, signature));
        assertFalse(SignedIntent.verify(KEY, account, by, other, device, key, true, signature));
        assertFalse(SignedIntent.verify(KEY, account, by, request, "phone-other", key, true, signature));
        assertFalse(SignedIntent.verify(KEY, account, by, request, device, changed, true, signature));
        assertFalse(SignedIntent.verify(KEY, account, by, request, device, key, false, signature));
        assertEquals(v.path("code").asText(), PhoneLinks.code(request, key), "both phones show the same digits");
    }

    @Test
    void theAppsRequestForMissedEventsHoldsForThatRequestOnly() {
        RehydrateRequest r = catchUp();
        assertTrue(SignedIntent.verify(KEY, r));
        for (RehydrateRequest changed : List.of(
                r.toBuilder().setClientId("1b5e1f3a-9d2c-3c4d-8e5f-6a7b8c9d0e1f").build(),
                r.toBuilder().setDeviceId("phone-other").build(),
                r.toBuilder().setClientTimestampMs(r.getClientTimestampMs() + 1).build(),
                r.toBuilder().setPosition(r.getPosition() - 1).build(),
                r.toBuilder().clearWalletHeads().build(),
                r.toBuilder().clearAutomergeChanges().build(),
                r.toBuilder().clearSignature().build()))
            assertFalse(SignedIntent.verify(KEY, changed), changed.toString());
    }

    @Test
    void onlyAPointOnTheCurveIsAKey() {
        byte[] off = KEY.clone();
        off[64] ^= 1;
        for (byte[] bad : List.of(new byte[0], new byte[65], off)) {
            assertFalse(SignedIntent.isKey(bad));
            assertFalse(SignedIntent.verify(bad, payment()));
        }
    }
}
