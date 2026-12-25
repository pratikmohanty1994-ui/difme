package dev.difme.core.cmd.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.difme.core.cmd.device.PaymentDevices;
import dev.difme.grpc.payments.v1.CheckCatchUpRequest;
import dev.difme.grpc.payments.v1.RehydrateRequest;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PaymentDeviceGrpcServiceTest {
    static final long NOW = 1_766_620_800_000L;
    Instant registered = Instant.ofEpochMilli(7);

    private long ask(String account, long at) {
        var s = new PaymentDeviceGrpcService();
        s.clock = Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC);
        s.devices = new PaymentDevices() {
            @Override public Instant registered(RehydrateRequest r, UUID a) { return registered; }
        };
        var r = RehydrateRequest.newBuilder().setClientId(account).setClientTimestampMs(at);
        return s.checkCatchUp(CheckCatchUpRequest.newBuilder().setRequest(r).build()).await().indefinitely().getRegisteredAtMs();
    }

    private Status.Code refusal(String account, long at) {
        return assertThrows(StatusRuntimeException.class, () -> ask(account, at)).getStatus().getCode();
    }

    @Test
    void aRequestIsGoodForItsPhoneAndForFiveMinutes() {
        String account = UUID.randomUUID().toString();
        assertEquals(7, ask(account, NOW));
        assertEquals(7, ask(account, NOW - 300_000));
        assertEquals(Status.Code.FAILED_PRECONDITION, refusal(account, NOW - 300_001));
        assertEquals(Status.Code.FAILED_PRECONDITION, refusal(account, NOW + 300_001));
        assertEquals(Status.Code.INVALID_ARGUMENT, refusal("wallet-demo", NOW));
        registered = null;
        assertEquals(Status.Code.PERMISSION_DENIED, refusal(account, 0), "a stranger hears nothing about its clock");
    }
}
