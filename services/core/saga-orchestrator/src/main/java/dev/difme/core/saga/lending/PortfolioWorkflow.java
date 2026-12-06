package dev.difme.core.saga.lending;

import io.temporal.activity.ActivityInterface;
import io.temporal.workflow.QueryMethod;
import io.temporal.workflow.SignalMethod;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import java.util.Map;

/**
 * The daily portfolio run (ADR-025) as a long-lived Temporal workflow: once a day it reads the book, classifies and
 * provisions it and posts the provision delta and each co-lending partner's share of new repayments; NPA-since dates, the provision held and open promises to pay are its
 * state, carried across continue-as-new. Promises are recorded by signal; the last run is queryable.
 */
@WorkflowInterface
public interface PortfolioWorkflow {
    String TASK_QUEUE = "difme-lending-portfolio";
    String ID = "lending-portfolio";

    record State(Map<String, String> npaSince, Map<String, Collections.Promise> promises, long provisionHeldMinor, PortfolioRun.Output last,
                 CoLendingRun.State coLending, AssetState assets) {
        public State {
            coLending = coLending == null ? CoLendingRun.State.EMPTY : coLending;   // states saved before co-lending was wired
            assets = assets == null ? AssetState.EMPTY : assets;                  // or before write-offs and restructuring
        }

        public State(Map<String, String> npaSince, Map<String, Collections.Promise> promises, long provisionHeldMinor, PortfolioRun.Output last,
                     CoLendingRun.State coLending) {
            this(npaSince, promises, provisionHeldMinor, last, coLending, null);
        }

        public State(Map<String, String> npaSince, Map<String, Collections.Promise> promises, long provisionHeldMinor, PortfolioRun.Output last) {
            this(npaSince, promises, provisionHeldMinor, last, null);
        }
    }

    @WorkflowMethod void run(State state);

    @SignalMethod void promise(String loanId, long amountMinor, String byDate);

    /** A loan identified as loss (officers, auditor, RBI inspection): LOSS from the next run, charged off per the policy. */
    @SignalMethod void identifyLoss(String loanId);

    /** A loan restructured in Fineract on that date (yyyy-MM-dd): an NPA through the policy's specified period. */
    @SignalMethod void restructured(String loanId, String date);

    /** Loans Fineract reports changed (a repayment, a delinquency change…): re-read and re-classified for the queue. */
    @SignalMethod void loansChanged(java.util.List<String> loanIds);

    @QueryMethod PortfolioRun.Output last();

    /** A transfer submitted to cmd-svc: its payment id (null when not submitted) and status. */
    record Payout(String paymentId, String status) {}

    /** Pays each co-lending partner's payable out of escrow (ADR-025). */
    @ActivityInterface
    interface Settlement {
        /**
         * Submits the transfer (escrow → partner, the partner's settlement accounts in the lending policy) to cmd-svc;
         * null when the partner has no settlement accounts or cmd-svc rejects it.
         */
        Payout pay(String idempotencyKey, String partner, long amountMinor, String reference);

        /** The settlement accounts the policy names by business key (created in the ledger before a pay-out). */
        java.util.List<String> ledgerAccounts();

        /** The payment's status from qry-svc (null while it is not projected yet). */
        String status(String paymentId);

        /** Books a completed pay-out in Fineract (payable → escrow bank). Idempotent per reference. */
        String book(String partner, long amountMinor, String date, String reference, String paymentId);
    }

    /** Re-reads some loans between daily runs (ADR-025 loan events): classes and cases only, nothing posted. */
    @ActivityInterface
    interface Refresh {
        PortfolioRun.Output refresh(java.util.List<String> loanIds, State state);
    }

    @ActivityInterface
    interface Activities {
        /** Runs the day: read the book, classify, post the delta. Idempotent per date (the journal reference is the date). */
        PortfolioRun.Output runDay(String date, State state);
    }
}
