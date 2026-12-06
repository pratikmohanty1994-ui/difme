package dev.difme.core.saga.kyc;

import static org.junit.jupiter.api.Assertions.*;

import dev.difme.core.common.process.KycActivities;
import dev.difme.core.common.process.KycApplication;
import dev.difme.core.common.process.KycOnboardingWorkflow;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowFailedException;
import io.temporal.client.WorkflowOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class KycOnboardingWorkflowTest {
    private static final String DIGEST = "n4bQgYhMfWWaL-qgxVrQFaO_TxsrC4Is0V1sFbDwCgg";
    private TestWorkflowEnvironment env;
    private final List<String> log = new CopyOnWriteArrayList<>();
    private final List<Map<String, Object>> events = new CopyOnWriteArrayList<>();
    private final List<Map<String, Object>> ready = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        env = TestWorkflowEnvironment.newInstance();
        env.newWorker(KycOnboardingWorkflow.TASK_QUEUE).registerWorkflowImplementationTypes(KycOnboardingWorkflowImpl.class);
        env.newWorker(KycActivities.TASK_QUEUE).registerActivitiesImplementations(new KycActivities() {
            public String ckycrLookup(String ref) { return "CKYC-SIM-1"; }
            public String openAccount(KycApplication a, boolean capped) { log.add("open:" + capped); return "1234567"; }
            public void freeze(String id, String why) { log.add("freeze:" + why); }
            public void release(String id) { log.add("release"); }
            public void credentialReady(String offer, Map<String, Object> claims) { ready.add(claims); }
            public void stepUp(Map<String, Object> e) { events.add(e); }
        });
        env.start();
    }

    @AfterEach
    void tearDown() { env.close(); }

    private KycOnboardingWorkflow start(String id, String path, boolean vcipOffered) {
        KycOnboardingWorkflow wf = env.getWorkflowClient().newWorkflowStub(KycOnboardingWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(KycOnboardingWorkflow.TASK_QUEUE).setWorkflowId("kyc-" + id).build());
        WorkflowClient.start(wf::run, new KycApplication(id, "cust_ref_" + id, path, vcipOffered, "acct-" + id, "offer-" + id, "Priya S"));
        return wf;
    }

    private KycOnboardingWorkflow.State result(KycOnboardingWorkflow wf) {
        return WorkflowClient.execute(wf::state).join();
    }

    private List<String> types() { return events.stream().map(e -> e.get("step") + ":" + e.get("outcome")).toList(); }

    @Test
    void fullKycOpensOnlyAfterEsignAndOfficerApproval() {
        KycOnboardingWorkflow wf = start("full1", "FULL_KYC_VCIP", false);
        env.sleep(Duration.ofHours(1));
        assertEquals("AWAITING_VCIP", wf.state().status());
        wf.esign(DIGEST);
        env.sleep(Duration.ofMinutes(1));
        assertEquals("AWAITING_VCIP", wf.state().status(), "eSign alone does not open the account");
        assertTrue(log.isEmpty());
        wf.vcip(new KycOnboardingWorkflow.Vcip("officer-7", true, "live, matched"));
        KycOnboardingWorkflow.State s = io.temporal.client.WorkflowStub.fromTyped(wf).getResult(KycOnboardingWorkflow.State.class);
        assertEquals("ACTIVE", s.status());
        assertEquals(List.of("open:false"), log);
        assertEquals("FULL_KYC_VCIP", ready.get(0).get("kyc_path"));
        assertEquals("XXXXXX4567", ready.get(0).get("account_ref"));
        assertFalse(ready.get(0).containsKey("balance_cap_minor"));
        assertEquals(List.of("vcip:requested", "vcip:completed"), types());
    }

    @Test
    void officerRefusalRejects() {
        KycOnboardingWorkflow wf = start("full2", "FULL_KYC_VCIP", false);
        wf.vcip(new KycOnboardingWorkflow.Vcip("officer-7", false, "not live"));
        KycOnboardingWorkflow.State s = io.temporal.client.WorkflowStub.fromTyped(wf).getResult(KycOnboardingWorkflow.State.class);
        assertEquals("REJECTED", s.status());
        assertTrue(log.isEmpty());
        assertTrue(ready.isEmpty());
    }

    @Test
    void cappedAccountRefusesBreachAndFreezesThenUpgradeReleases() {
        KycOnboardingWorkflow wf = start("cap1", "CAPPED_OTP_EKYC", false);
        env.sleep(Duration.ofMinutes(1));
        assertEquals("CAPPED", wf.state().status());
        assertEquals(KycPolicy.CAPPED_BALANCE_MINOR, ((Number) ready.get(0).get("balance_cap_minor")).longValue());
        assertNotNull(ready.get(0).get("kyc_upgrade_due"));
        wf.credit(new KycOnboardingWorkflow.Credit(90_000_00L, false, "neft-1"));
        wf.credit(new KycOnboardingWorkflow.Credit(90_000_00L, false, "neft-1")); // the same credit again: applied once
        wf.debit(50_000_00L);
        wf.credit(new KycOnboardingWorkflow.Credit(50_000_00L, false, "neft-2"));
        env.sleep(Duration.ofMinutes(1));
        assertEquals("CAPPED", wf.state().status());
        assertEquals(90_000_00L, wf.state().balanceMinor());
        assertEquals(140_000_00L, wf.state().creditsThisYearMinor());
        wf.debit(85_000_00L);
        wf.credit(new KycOnboardingWorkflow.Credit(70_000_00L, false, "neft-3")); // balance 75k fits; annual credits would reach 2.1 lakh
        env.sleep(Duration.ofMinutes(1));
        assertEquals("FROZEN", wf.state().status());
        assertEquals(140_000_00L, wf.state().creditsThisYearMinor(), "the breaching credit is not applied");
        assertEquals(5_000_00L, wf.state().balanceMinor());
        assertTrue(log.contains("freeze:credits this financial year would exceed the OTP e-KYC limit"));
        wf.esign(DIGEST);
        wf.vcip(new KycOnboardingWorkflow.Vcip("officer-2", true, ""));
        KycOnboardingWorkflow.State s = io.temporal.client.WorkflowStub.fromTyped(wf).getResult(KycOnboardingWorkflow.State.class);
        assertEquals("ACTIVE", s.status());
        assertEquals("FULL_KYC_VCIP", s.path());
        assertEquals(List.of("open:true", "freeze:credits this financial year would exceed the OTP e-KYC limit", "release"), log);
        assertEquals(List.of("otp:completed", "upgrade_deadline:requested", "cap_breach:failed", "upgrade_deadline:completed"), types());
    }

    @Test
    void cappedAccountFreezesWhenTheYearRunsOut() {
        KycOnboardingWorkflow wf = start("cap2", "CAPPED_OTP_EKYC", false);
        env.sleep(Duration.ofDays(364));
        assertEquals("CAPPED", wf.state().status());
        env.sleep(Duration.ofDays(2));
        assertEquals("FROZEN", wf.state().status());
        assertTrue(log.contains("freeze:full KYC not completed within the upgrade window"));
        wf.esign(DIGEST);
        wf.vcip(new KycOnboardingWorkflow.Vcip("officer-2", true, ""));
        assertEquals("ACTIVE", io.temporal.client.WorkflowStub.fromTyped(wf).getResult(KycOnboardingWorkflow.State.class).status());
    }

    @Test
    void eddNeedsVcipOfferedAndAnOwnAccountFirstCredit() {
        KycOnboardingWorkflow refused = start("edd0", "NON_F2F_EDD", false);
        assertEquals("REJECTED", io.temporal.client.WorkflowStub.fromTyped(refused).getResult(KycOnboardingWorkflow.State.class).status());
        assertTrue(log.isEmpty());

        KycOnboardingWorkflow wf = start("edd1", "NON_F2F_EDD", true);
        env.sleep(Duration.ofMinutes(1));
        assertEquals("AWAITING_FIRST_CREDIT", wf.state().status());
        wf.credit(new KycOnboardingWorkflow.Credit(10_000_00L, false, "third-party"));
        env.sleep(Duration.ofMinutes(1));
        assertEquals("AWAITING_FIRST_CREDIT", wf.state().status());
        assertEquals(0, wf.state().balanceMinor());
        wf.credit(new KycOnboardingWorkflow.Credit(10_000_00L, true, "own-account"));
        KycOnboardingWorkflow.State s = io.temporal.client.WorkflowStub.fromTyped(wf).getResult(KycOnboardingWorkflow.State.class);
        assertEquals("ACTIVE", s.status());
        assertEquals(10_000_00L, s.balanceMinor());
        assertTrue(events.stream().filter(e -> "edd1".equals(e.get("application_id"))).allMatch(e -> "HIGH".equals(e.get("risk"))));
    }

    @Test
    void aadhaarLikeReferenceIsRefused() {
        KycOnboardingWorkflow wf = env.getWorkflowClient().newWorkflowStub(KycOnboardingWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(KycOnboardingWorkflow.TASK_QUEUE).setWorkflowId("kyc-bad").build());
        assertThrows(WorkflowFailedException.class, () -> wf.run(new KycApplication("bad", "x2345 6789 0123x", "FULL_KYC_VCIP", false, "a", null, null)));
        assertTrue(events.isEmpty());
    }

    @Test
    void financialYear() {
        assertEquals("2026-27", KycPolicy.financialYear(java.time.Instant.parse("2026-04-01T00:00:00+05:30").toEpochMilli()));
        assertEquals("2025-26", KycPolicy.financialYear(java.time.Instant.parse("2026-03-31T23:59:00+05:30").toEpochMilli()));
    }
}
