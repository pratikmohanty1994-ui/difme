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

    /** ADR-025: the partner payable is paid out of escrow through cmd-svc, booked when completed; the rest carries. */
    @Test
    void paysThePartnerPayableOutOfEscrowAndCarriesTheRest() throws Exception {
        TestWorkflowEnvironment env = TestWorkflowEnvironment.newInstance();
        List<PortfolioWorkflow.State> seen = new CopyOnWriteArrayList<>();
        List<String> calls = new CopyOnWriteArrayList<>();
        try {
            var w = env.newWorker(PortfolioWorkflow.TASK_QUEUE);
            w.registerWorkflowImplementationTypes(PortfolioWorkflowImpl.class);
            w.registerActivitiesImplementations((PortfolioWorkflow.Activities) (date, s) -> {
                seen.add(s);
                var out = new PortfolioRun(LendingTest.P).run(new PortfolioRun.Input(List.of(), s.npaSince(), s.promises(), s.provisionHeldMinor()),
                        java.time.LocalDate.parse(date));
                // day 1: bank-a is owed 7,000 and bank-b 3,000; day 2: bank-a 1,000 more
                java.util.Map<String, Long> payable = seen.size() == 1 ? java.util.Map.of("bank-a", 7_000L, "bank-b", 3_000L) : java.util.Map.of("bank-a", 1_000L);
                return out.with(new CoLendingRun.Result(List.of(), s.coLending(), payable));
            }, new PortfolioWorkflow.Settlement() {
                public PortfolioWorkflow.Payout pay(String key, String partner, long amount, String reference) {
                    assertTrue(dev.difme.core.common.Uuid7.isValid(key), key);
                    calls.add("pay " + partner + " " + amount);
                    return partner.equals("bank-a") ? new PortfolioWorkflow.Payout("pay-" + amount, "ACCEPTED") : null;   // bank-b: no accounts
                }

                public List<String> ledgerAccounts() { return List.of("bank-a-clm-settlement", "difme-clm-escrow"); }

                public String status(String paymentId) {
                    calls.add("status " + paymentId);
                    return "COMPLETED";
                }

                public String book(String partner, long amount, String date, String reference, String paymentId) {
                    calls.add("book " + partner + " " + amount + " " + paymentId);
                    return reference;
                }
            });
            env.newWorker(dev.difme.core.common.process.AccountActivities.TASK_QUEUE).registerActivitiesImplementations(new dev.difme.core.common.process.AccountActivities() {
                public String createLedgerAccount(dev.difme.core.common.process.ProvisioningInput in, long limit) {
                    calls.add("account " + in.businessKey());
                    return dev.difme.core.common.LedgerAccounts.idOf(in.businessKey()).toString();
                }

                public long dailyLimit(String channel, String riskLevel) { return 0; }
            });
            env.start();
            var wf = env.getWorkflowClient().newWorkflowStub(PortfolioWorkflow.class,
                    WorkflowOptions.newBuilder().setTaskQueue(PortfolioWorkflow.TASK_QUEUE).setWorkflowId(PortfolioWorkflow.ID + "-settle").build());
            WorkflowClient.start(wf::run, (PortfolioWorkflow.State) null);
            env.sleep(Duration.ofDays(2).plusHours(2));
            assertTrue(seen.size() >= 3, "ran three days");
            assertEquals(java.util.Map.of("bank-b", 3_000L), seen.get(1).coLending().unsettled(), "bank-a paid, bank-b carried");
            assertEquals(java.util.Map.of("bank-b", 3_000L), seen.get(2).coLending().unsettled(), "carried again (nothing new for bank-b)");
            assertTrue(calls.indexOf("account difme-clm-escrow") >= 0 && calls.indexOf("account difme-clm-escrow") < calls.indexOf("pay bank-a 7000"),
                    "the settlement accounts exist before the first pay-out: " + calls);
            assertTrue(calls.containsAll(List.of("pay bank-a 7000", "status pay-7000", "book bank-a 7000 pay-7000", "pay bank-b 3000",
                    "pay bank-a 1000", "book bank-a 1000 pay-1000")), calls.toString());
        } finally {
            env.close();
        }
    }
}
