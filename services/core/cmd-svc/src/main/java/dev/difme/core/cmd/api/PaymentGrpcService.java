package dev.difme.core.cmd.api;

import dev.difme.core.cmd.app.PaymentService;
import dev.difme.core.cmd.device.OfflineReserve;
import dev.difme.core.cmd.device.PaymentDevices;
import dev.difme.core.cmd.domain.SubmitPayment;
import dev.difme.core.common.Money;
import dev.difme.core.common.Uuid7;
import dev.difme.grpc.payments.v1.PaymentCommandService;
import dev.difme.grpc.payments.v1.SubmitPaymentRequest;
import dev.difme.grpc.payments.v1.SubmitPaymentResponse;
import io.grpc.Status;
import io.quarkus.grpc.GrpcService;
import io.smallrye.common.annotation.RunOnVirtualThread;
import io.smallrye.mutiny.Uni;
import jakarta.inject.Inject;
import java.util.Arrays;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/** gRPC bridge target for the Quinn hub (PDF §5.2 / §7.1 step 2). What a phone pays comes out of its reserve (ADR-016). */
@GrpcService
public class PaymentGrpcService implements PaymentCommandService {
    @Inject PaymentService service;
    @Inject PaymentDevices devices;

    /** Models whose score may refuse a payment. None until one was trained on real payments. */
    @ConfigProperty(name = "difme.edge-scores.refusing-models") Optional<Set<String>> refusing;

    /**
     * The verdict is the hub's (it had the verifier appraise the evidence), about the key in the request: it counts for the
     * phone only if that is the key it was linked with. A score no model made is no score.
     */
    static SubmitPayment.EdgeScore edge(SubmitPaymentRequest r, byte[] linkedKey, Set<String> refusing) {
        return r.getAttested() && !r.getScoreModel().isEmpty() && Arrays.equals(linkedKey, r.getDeviceKey().toByteArray())
                ? new SubmitPayment.EdgeScore(r.getDeviceId(), r.getEdgeFraudScore(), r.getScoreModel(), refusing.contains(r.getScoreModel())) : null;
    }

    @Override
    @RunOnVirtualThread
    public Uni<SubmitPaymentResponse> submitPayment(SubmitPaymentRequest r) {
        SubmitPayment cmd;
        try {
            cmd = command(r, null);
        } catch (IllegalArgumentException e) {   // a key that is no UUIDv7, an account that is no UUID, an amount or currency that can't be
            return Uni.createFrom().failure(Status.INVALID_ARGUMENT.withDescription(e.getMessage()).asRuntimeException());
        }
        String refusal = devices.refusal(r, cmd.debitAccountId());
        if (refusal != null) return Uni.createFrom().failure(Status.PERMISSION_DENIED.withDescription(refusal).asRuntimeException());
        if (r.getAttested()) cmd = command(r, edge(r, devices.linkedKey(cmd.debitAccountId(), r.getDeviceId()), refusing.orElse(Set.of())));
        PaymentService.Outcome o = service.submit(cmd, r.getTraceId());
        SubmitPaymentResponse.Status status = switch (o.status()) {
            case "DUPLICATE" -> SubmitPaymentResponse.Status.STATUS_DUPLICATE;
            case "REJECTED" -> SubmitPaymentResponse.Status.STATUS_REJECTED_FRAUD;
            case "REJECTED_RATE_LIMIT" -> SubmitPaymentResponse.Status.STATUS_REJECTED_RATE_LIMIT;
            default -> SubmitPaymentResponse.Status.STATUS_ACCEPTED;
        };
        SubmitPaymentResponse.Builder b = SubmitPaymentResponse.newBuilder().setStatus(status);
        if (o.paymentId() != null) b.setPaymentId(o.paymentId().toString());
        if (o.workflowId() != null) b.setWorkflowId(o.workflowId());
        return Uni.createFrom().item(b.build());
    }

    /** @throws IllegalArgumentException saying what is wrong with the request */
    static SubmitPayment command(SubmitPaymentRequest r, SubmitPayment.EdgeScore edge) {
        if (!Uuid7.isValid(r.getIdempotencyKey())) throw new IllegalArgumentException("idempotency_key must be UUIDv7");
        return new SubmitPayment(UUID.fromString(r.getIdempotencyKey()), UUID.fromString(r.getDebitAccountId()),
                UUID.fromString(r.getCreditAccountId()), new Money(r.getAmount().getAmountMinor(), r.getAmount().getCurrency()),
                r.getChannel().name().replace("CHANNEL_", ""), edge,
                r.getTargetBank().isEmpty() ? null : r.getTargetBank(),
                OfflineReserve.of(UUID.fromString(r.getDebitAccountId()), r.getDeviceId()));
    }
}
