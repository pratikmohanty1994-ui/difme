package dev.difme.core.cmd.api;

import dev.difme.core.cmd.device.PaymentDevices;
import dev.difme.grpc.payments.v1.CheckCatchUpRequest;
import dev.difme.grpc.payments.v1.CheckCatchUpResponse;
import dev.difme.grpc.payments.v1.PaymentDeviceService;
import dev.difme.grpc.payments.v1.RehydrateRequest;
import io.grpc.Status;
import io.quarkus.grpc.GrpcService;
import io.smallrye.common.annotation.RunOnVirtualThread;
import io.smallrye.mutiny.Uni;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/** Tells rehydration-svc whether a request to catch up is a registered phone's own (ADR-016). */
@GrpcService
public class PaymentDeviceGrpcService implements PaymentDeviceService {
    /** How far a phone's clock may be off. A request somebody recorded is of no use after that. */
    static final Duration WINDOW = Duration.ofMinutes(5);

    @Inject PaymentDevices devices;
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
        return Uni.createFrom().item(CheckCatchUpResponse.newBuilder().setRegisteredAtMs(registered.toEpochMilli()).build());
    }

    private static Uni<CheckCatchUpResponse> refuse(Status status, String why) {
        return Uni.createFrom().failure(status.withDescription(why).asRuntimeException());
    }
}
