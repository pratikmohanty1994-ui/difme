package dev.difme.core.cmd.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.protobuf.ByteString;
import dev.difme.core.cmd.device.OfflineReserve;
import dev.difme.core.cmd.device.PaymentDevices;
import dev.difme.grpc.payments.v1.CheckCatchUpRequest;
import dev.difme.grpc.payments.v1.CheckCatchUpResponse;
import dev.difme.grpc.payments.v1.RehydrateRequest;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import jakarta.ws.rs.WebApplicationException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PaymentDeviceGrpcServiceTest {
    static final long NOW = 1_766_620_800_000L;
    Instant registered = Instant.ofEpochMilli(7);
    RuntimeException merge;
    List<String> heads;

    private CheckCatchUpResponse answer(String account, long at) {
        var s = new PaymentDeviceGrpcService();
        s.clock = Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC);
        s.devices = new PaymentDevices() {
            @Override public Instant registered(RehydrateRequest r, UUID a) { return registered; }
        };
        s.reserve = new OfflineReserve() {
            @Override public Merged merge(UUID a, String device, byte[] changes, List<String> h) {
                if (merge != null) throw merge;
                heads = h;
                return new Merged(new byte[] {1}, List.of("ab".repeat(32)), true);
            }
        };
        var r = RehydrateRequest.newBuilder().setClientId(account).setClientTimestampMs(at).setWalletHeads(ByteString.copyFrom(new byte[64]));
        return s.checkCatchUp(CheckCatchUpRequest.newBuilder().setRequest(r).build()).await().indefinitely();
    }

    private long ask(String account, long at) { return answer(account, at).getRegisteredAtMs(); }

    private Status.Code refusal(String account, long at) {
        return assertThrows(StatusRuntimeException.class, () -> ask(account, at)).getStatus().getCode();
    }

    @Test
    void thePhoneGetsTheBanksWallet() {
        String account = UUID.randomUUID().toString();
        var w = answer(account, NOW).getWallet();
        assertEquals(List.of("00".repeat(32), "00".repeat(32)), heads);
        assertEquals(32, w.getHeads().size());
        assertEquals(1, w.getChanges().size());
        merge = new WebApplicationException(422);
        assertEquals(Status.Code.INVALID_ARGUMENT, refusal(account, NOW));
        merge = new WebApplicationException(503);
        assertThrows(WebApplicationException.class, () -> ask(account, NOW));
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
