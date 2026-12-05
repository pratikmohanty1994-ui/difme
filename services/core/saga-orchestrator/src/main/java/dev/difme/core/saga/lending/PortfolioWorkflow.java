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
                 CoLendingRun.State coLending) {
        public State {
            coLending = coLending == null ? CoLendingRun.State.EMPTY : coLending;   // states saved before co-lending was wired
        }

        public State(Map<String, String> npaSince, Map<String, Collections.Promise> promises, long provisionHeldMinor, PortfolioRun.Output last) {
            this(npaSince, promises, provisionHeldMinor, last, null);
        }
    }

    @WorkflowMethod void run(State state);

    @SignalMethod void promise(String loanId, long amountMinor, String byDate);

    @QueryMethod PortfolioRun.Output last();

    @ActivityInterface
    interface Activities {
        /** Runs the day: read the book, classify, post the delta. Idempotent per date (the journal reference is the date). */
        PortfolioRun.Output runDay(String date, State state);
    }
}
