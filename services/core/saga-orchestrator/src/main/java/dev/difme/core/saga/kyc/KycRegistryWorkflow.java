package dev.difme.core.saga.kyc;

import dev.difme.core.common.process.KycActivities;
import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import java.time.Duration;

/** Once a day: the central registry's entries of our customers that another institution changed (ADR-035, simulated registry). */
@WorkflowInterface
public interface KycRegistryWorkflow {
    String ID = "kyc-registry-updates", CRON = "30 1 * * *";

    /** Answers how many entries were read. */
    @WorkflowMethod
    int run();

    final class Impl implements KycRegistryWorkflow {
        private final KycActivities acts = Workflow.newActivityStub(KycActivities.class, ActivityOptions.newBuilder().setTaskQueue(KycActivities.TASK_QUEUE)
                .setStartToCloseTimeout(Duration.ofMinutes(5)).setScheduleToCloseTimeout(Duration.ofHours(20))
                .setRetryOptions(RetryOptions.newBuilder().setInitialInterval(Duration.ofSeconds(10)).setMaximumInterval(Duration.ofMinutes(10)).build()).build());

        @Override
        public int run() { return acts.registryUpdates(); }
    }
}
