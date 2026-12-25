package dev.difme.core.cmd.saga;

import dev.difme.core.cmd.app.PaymentMetrics;
import dev.difme.core.cmd.flags.Flags;
import dev.difme.core.cmd.ledger.LedgerClient;
import dev.difme.core.cmd.persistence.PaymentRepository;
import dev.difme.core.common.Uuid7;
import dev.difme.core.common.events.PaymentEvent;
import dev.difme.core.common.saga.PaymentActivities;
import dev.difme.core.common.saga.TransferInput;
import dev.difme.core.consistency.Consistency;
import dev.difme.core.consistency.ConsistencyProfile;
import io.agroal.api.AgroalDataSource;
import io.temporal.activity.Activity;
import io.temporal.failure.ApplicationFailure;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

/**
 * Saga step implementations (PDF §7.2). Each step's side effect is keyed by (paymentId, step):
 * TigerBeetle transfer ids are name-based UUIDs and SQL writes are upserts — retries are no-ops.
 */
@ApplicationScoped
public class PaymentActivitiesImpl implements PaymentActivities {
    @Inject LedgerClient ledger;
    @Inject PaymentRepository repository;
    @Inject AgroalDataSource db;
    @Inject io.micrometer.core.instrument.MeterRegistry metrics;
    @Inject PaymentMetrics payments;
    @Inject Flags flags;
    static final String SWITCHED_OFF = "SagaStepSwitchedOff";
    static final java.util.List<String> NOTHING_TO_REFUND =
            java.util.List.of("PendingTransferNotFound", "PendingTransferAlreadyVoided", "PendingTransferExpired");
    Clock clock = Clock.systemUTC();

    static UUID stepId(String paymentId, String step) {
        return dev.difme.core.common.StepIds.of(paymentId, step);
    }

    /**
     * The operators' switch (flag kill-saga-step): the payment is given up here and what it did so far is undone. Only on
     * the first attempt: an earlier one may have done the step with its answer lost, and undoing a credit that was made
     * is impossible. Refunds and cancellations have no switch.
     */
    private void unlessSwitchedOff(String step) {
        if (step.equals(flags.killedSagaStep()) && Activity.getExecutionContext().getInfo().getAttempt() <= 1)
            throw ApplicationFailure.newNonRetryableFailure("step " + step + " is switched off", SWITCHED_OFF);
    }

    @Override
    public String debitSource(TransferInput in) {
        unlessSwitchedOff("debit-account");
        return payments.timed("difme_ledger_write_seconds", () -> ledger.pending(stepId(in.paymentId(), "debit"),
                UUID.fromString(in.debitAccountId()), UUID.fromString(in.creditAccountId()), in.amountMinor()));
    }

    @Override
    @ConsistencyProfile(Consistency.SERIALIZABLE)
    public String reserveSettlement(TransferInput in) {
        unlessSwitchedOff("reserve-settlement");
        UUID id = stepId(in.paymentId(), "reserve");
        return payments.timed("difme_settlement_write_seconds", () -> {
            exec("INSERT INTO settlement.reservation (reservation_id, payment_id, bank_pair, amount_minor, status, updated_at) "
                    + "VALUES (?, ?::uuid, ?, ?, 'RESERVED', ?) ON CONFLICT (payment_id) DO NOTHING",
                    id, in.paymentId(), "self->" + in.targetBank(), in.amountMinor(), Timestamp.from(clock.instant()));
            return id.toString();
        });
    }

    @Override
    public void notifyTargetBank(TransferInput in) {
        unlessSwitchedOff("notify-target-bank");
        // Settlement instruction row is the durable record; the bank gateway adapter (UPI/ISO 20022) reads it via CDC.
        exec("INSERT INTO settlement.instruction (instruction_id, payment_id, target_bank, status, sent_at) "
                + "VALUES (?, ?::uuid, ?, 'SENT', ?) ON CONFLICT (payment_id) DO NOTHING",
                stepId(in.paymentId(), "notify"), in.paymentId(), String.valueOf(in.targetBank()), Timestamp.from(clock.instant()));
    }

    @Override
    public String creditBeneficiary(TransferInput in) {
        unlessSwitchedOff("credit-beneficiary");
        return payments.timed("difme_ledger_write_seconds",
                () -> ledger.postPending(stepId(in.paymentId(), "credit"), stepId(in.paymentId(), "debit")));
    }

    @Override
    @ConsistencyProfile(Consistency.SERIALIZABLE)
    public void releaseSettlement(TransferInput in) {
        exec("UPDATE settlement.reservation SET status = 'RELEASED', updated_at = ? WHERE payment_id = ?::uuid AND status = 'RESERVED'",
                Timestamp.from(clock.instant()), in.paymentId());
    }

    @Override
    public void markCompleted(TransferInput in, String ledgerTransferId) {
        Instant now = clock.instant();
        repository.record(new PaymentEvent.PaymentCompleted(Uuid7.derived(now, stepId(in.paymentId(), "done").getLeastSignificantBits()),
                UUID.fromString(in.paymentId()), now, in.paymentId(), ledgerTransferId,
                // nosemgrep: difme-idempotency-key-must-be-uuid7 (checked when the payment was taken)
                UUID.fromString(in.idempotencyKey()), UUID.fromString(in.debitAccountId()), UUID.fromString(in.creditAccountId())), in.traceId());
        payments.ended(UUID.fromString(in.paymentId()), PaymentMetrics.End.COMPLETED, in.targetBank(), now);
    }

    @Override
    public void refundSource(TransferInput in) {
        try {
            ledger.voidPending(stepId(in.paymentId(), "refund"), stepId(in.paymentId(), "debit"));
        } catch (LedgerClient.LedgerRejected e) {
            // Nothing left to refund: the pending debit never existed, was already voided, or expired (TigerBeetle
            // releases expired pending amounts itself). Anything else is retried by Temporal until it succeeds.
            if (NOTHING_TO_REFUND.stream().noneMatch(e.getMessage()::contains)) {
                compensationFailed("refund");
                throw e;
            }
        } catch (RuntimeException e) {
            compensationFailed("refund");
            throw e;
        }
    }

    @Override
    @ConsistencyProfile(Consistency.SERIALIZABLE)
    public void cancelReservation(TransferInput in) {
        try {
            cancelReservationRow(in);
        } catch (RuntimeException e) {
            compensationFailed("cancel-reservation");
            throw e;
        }
    }

    private void compensationFailed(String step) {
        metrics.counter("difme_compensation_failures_total", "step", step).increment();
    }

    private void cancelReservationRow(TransferInput in) {
        exec("UPDATE settlement.reservation SET status = 'COMPENSATED', updated_at = ? WHERE payment_id = ?::uuid AND status = 'RESERVED'",
                Timestamp.from(clock.instant()), in.paymentId());
    }

    @Override
    public void markCompensated(TransferInput in, String failedStep, String reason) {
        Instant now = clock.instant();
        repository.record(new PaymentEvent.PaymentCompensated(Uuid7.derived(now, stepId(in.paymentId(), "comp").getLeastSignificantBits()),
                UUID.fromString(in.paymentId()), now, in.paymentId(), failedStep, reason,
                // nosemgrep: difme-idempotency-key-must-be-uuid7 (checked when the payment was taken)
                UUID.fromString(in.idempotencyKey()), UUID.fromString(in.debitAccountId()), UUID.fromString(in.creditAccountId())), in.traceId());
        // refused at the debit (no money, closed account): the customer's side, not a failure of ours; a switch is ours
        payments.ended(UUID.fromString(in.paymentId()), "debit".equals(failedStep) && !reason.contains(SWITCHED_OFF) ? PaymentMetrics.End.REJECTED : PaymentMetrics.End.COMPENSATED,
                in.targetBank(), now);
    }

    private void exec(String sql, Object... args) {
        try (Connection c = db.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            ps.executeUpdate();
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
