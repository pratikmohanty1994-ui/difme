package dev.difme.core.cmd.api;

import dev.difme.core.cmd.device.OfflineReserve;
import dev.difme.core.cmd.device.PaymentDevices;
import dev.difme.grpc.payments.v1.CheckCatchUpRequest;
import dev.difme.grpc.payments.v1.CheckCatchUpResponse;
import dev.difme.grpc.payments.v1.PaymentDeviceService;
import dev.difme.grpc.payments.v1.RehydrateRequest;
import dev.difme.grpc.payments.v1.WalletUpdate;
import com.google.protobuf.ByteString;
import io.grpc.Status;
import io.quarkus.grpc.GrpcService;
import io.smallrye.common.annotation.RunOnVirtualThread;
import io.smallrye.mutiny.Uni;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/** For rehydration-svc: whether a request to catch up is a registered phone's own, and the bank's side of its wallet (ADR-016). */
@GrpcService
public class PaymentDeviceGrpcService implements PaymentDeviceService {
    /** How far a phone's clock may be off. A request somebody recorded is of no use after that. */
    static final Duration WINDOW = Duration.ofMinutes(5);

    private static final int HASH = 32;

    @Inject PaymentDevices devices;
    @Inject OfflineReserve reserve;
    Clock clock = Clock.systemUTC();

    @Override
    @RunOnVirtualThread
    public Uni<CheckCatchUpResponse> checkCatchUp(CheckCatchUpRequest check) {
        RehydrateRequest r = check.getRequest();
        UUID account;
        try {
            account = UUID.fromString(r.getClientId());
        } catch (IllegalArgumentException e) {
            return refuse(Status.INVALID_ARGUMENT, "client_id must be an account id");
        }
        Instant registered = devices.registered(r, account);
        if (registered == null) return refuse(Status.PERMISSION_DENIED, "not signed by a device registered for the account");
        if (Math.abs(clock.millis() - r.getClientTimestampMs()) > WINDOW.toMillis()) return refuse(Status.FAILED_PRECONDITION, "the phone's clock is wrong");
        OfflineReserve.Merged m;
        try {
            m = reserve.merge(account, r.getDeviceId(), r.getAutomergeChanges().toByteArray(), heads(r.getWalletHeads().toByteArray()));
        } catch (WebApplicationException e) {
            if (e.getResponse().getStatus() != 422) throw e;
            return refuse(Status.INVALID_ARGUMENT, "the phone's wallet holds changes that are not its own");
        }
        return Uni.createFrom().item(CheckCatchUpResponse.newBuilder().setRegisteredAtMs(registered.toEpochMilli()).setWallet(WalletUpdate.newBuilder()
                .setChanges(ByteString.copyFrom(m.changes())).setHeads(ByteString.copyFrom(HexFormat.of().parseHex(String.join("", m.heads())))).setComplete(m.complete())).build());
    }

    private static List<String> heads(byte[] b) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i + HASH <= b.length; i += HASH) out.add(HexFormat.of().formatHex(b, i, i + HASH));
        return out;
    }

    private static Uni<CheckCatchUpResponse> refuse(Status status, String why) {
        return Uni.createFrom().failure(status.withDescription(why).asRuntimeException());
    }
}
