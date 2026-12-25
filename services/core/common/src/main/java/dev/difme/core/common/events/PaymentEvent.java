package dev.difme.core.common.events;

import dev.difme.core.common.Money;
import dev.difme.core.common.projection.PaymentView;
import io.quarkus.runtime.annotations.RegisterForReflection;
import java.time.Instant;
import java.util.UUID;

/**
 * Domain events written to the outbox and published as CloudEvents (api/asyncapi). Each names the payment's accounts and
 * the caller's own key: a reader that starts in the middle (a phone catching up) can tell whose payment ended. Events
 * from before 2026-12-25 have nulls there in the three outcomes.
 *
 * <p>Registered for the native services (projection-svc, replay-engine): they read and write these with an ObjectMapper of
 * their own, which Quarkus does not see, and an event that cannot be read counts as poison (cluster run 23, 2026-12-25).
 */
@RegisterForReflection(targets = {PaymentEvent.PaymentInitiated.class, PaymentEvent.PaymentCompleted.class,
        PaymentEvent.PaymentCompensated.class, PaymentEvent.PaymentRejected.class, Money.class, PaymentView.class})
public sealed interface PaymentEvent {
    UUID eventId();
    UUID paymentId();
    Instant occurredAt();
    UUID idempotencyKey();

    record PaymentInitiated(UUID eventId, UUID paymentId, Instant occurredAt, UUID idempotencyKey,
                            UUID debitAccountId, UUID creditAccountId, Money amount, String channel,
                            Double edgeFraudScore, String targetBank) implements PaymentEvent {}

    record PaymentCompleted(UUID eventId, UUID paymentId, Instant occurredAt, String workflowId,
                            String ledgerTransferId, UUID idempotencyKey, UUID debitAccountId, UUID creditAccountId) implements PaymentEvent {}

    record PaymentCompensated(UUID eventId, UUID paymentId, Instant occurredAt, String workflowId,
                              String failedStep, String reason, UUID idempotencyKey, UUID debitAccountId,
                              UUID creditAccountId) implements PaymentEvent {}

    record PaymentRejected(UUID eventId, UUID paymentId, Instant occurredAt, String reason, UUID idempotencyKey,
                           UUID debitAccountId, UUID creditAccountId) implements PaymentEvent {}

    static String typeOf(PaymentEvent e) {
        return "dev.difme.payments." + e.getClass().getSimpleName() + ".v1";
    }
}
