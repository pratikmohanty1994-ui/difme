package dev.difme.core.common.events;

import dev.difme.core.common.Money;
import java.time.Instant;
import java.util.UUID;

/**
 * Domain events written to the outbox and published as CloudEvents (api/asyncapi). Each names the payment's accounts and
 * the caller's own key: a reader that starts in the middle (a phone catching up) can tell whose payment ended. Events
 * from before 2026-12-25 have nulls there in the three outcomes.
 */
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
