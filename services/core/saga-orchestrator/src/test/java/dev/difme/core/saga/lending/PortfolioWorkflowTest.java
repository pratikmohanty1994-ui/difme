package dev.difme.core.saga.lending;

import static org.junit.jupiter.api.Assertions.*;

import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class PortfolioWorkflowTest {
    @Test
    void runsDailyCarryingNpaStateAndPromises() throws Exception {
        TestWorkflowEnvironment env = TestWorkflowEnvironment.newInstance();
        List<PortfolioWorkflow.State> seen = new CopyOnWriteArrayList<>();
        try {
            var w = env.newWorker(PortfolioWorkflow.TASK_QUEUE);
            w.registerWorkflowImplementationTypes(PortfolioWorkflowImpl.class);
            w.registerActivitiesImplementations((PortfolioWorkflow.Activities) (date, s) -> {
                seen.add(s);
                var loans = List.of(LendingTest.loan("1", "a", 100_000, 0, seen.size() == 1 ? 120 : 45));
                return new PortfolioRun(LendingTest.P).run(new PortfolioRun.Input(loans, s.npaSince(), s.promises(), s.provisionHeldMinor()),
                        java.time.LocalDate.parse(date));
            });
            env.start();
            var wf = env.getWorkflowClient().newWorkflowStub(PortfolioWorkflow.class,
                    WorkflowOptions.newBuilder().setTaskQueue(PortfolioWorkflow.TASK_QUEUE).setWorkflowId(PortfolioWorkflow.ID).build());
            WorkflowClient.start(wf::run, (PortfolioWorkflow.State) null);
            wf.promise("1", 5_000, "2030-01-01");
            env.sleep(Duration.ofDays(1).plusHours(2));
            assertTrue(seen.size() >= 2, "ran again the next day");
            var second = seen.get(1);
            assertTrue(second.npaSince().containsKey("1"), "NPA date carried across continue-as-new");
            assertEquals(25_000, second.provisionHeldMinor(), "held = yesterday's requirement");
            assertTrue(second.promises().containsKey("1"));
            var stub = env.getWorkflowClient().newWorkflowStub(PortfolioWorkflow.class, PortfolioWorkflow.ID);
            assertEquals(Irac.Asset.SUBSTANDARD, stub.last().results().get(0).asset(), "45 DPD after NPA stays NPA");
        } finally {
            env.close();
        }
    }
}
