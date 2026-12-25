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
    /** The fraud screen's verdict by application id (NO_ALERT otherwise). */
    private final Map<String, String> verdicts = new java.util.concurrent.ConcurrentHashMap<>();

    /** The outside parties: what each says, by application id (all is well otherwise). */
    private final Map<String, KycActivities.PanCheck> pans = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, List<String>> registry = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile KycActivities.NumberProof proof = new KycActivities.NumberProof("RECEIVED", "simA", 0);
    private volatile String simNow = "simA";
    private volatile boolean outsideDown;
    private final List<String> filed = new CopyOnWriteArrayList<>(), forgotten = new CopyOnWriteArrayList<>();

    private <T> T up(T v) {
        if (outsideDown) throw new IllegalStateException("HTTP 503");
        return v;
    }

    /** What the core says the account holds when it is to be closed. */
    private volatile long balance;
    /** The core's books of a capped account, and how often they were read. */
    private volatile KycActivities.Ledger books = new KycActivities.Ledger(0, 0, "2026-27");
    private final java.util.concurrent.atomic.AtomicInteger ledgerReads = new java.util.concurrent.atomic.AtomicInteger();

    @BeforeEach
    void setUp() {
        env = TestWorkflowEnvironment.newInstance();
        env.newWorker(KycOnboardingWorkflow.TASK_QUEUE).registerWorkflowImplementationTypes(KycOnboardingWorkflowImpl.class, KycRegistryWorkflow.Impl.class);
        env.newWorker(KycActivities.TASK_QUEUE).registerActivitiesImplementations(new KycActivities() {
            public String ckycrLookup(String ref) { return "CKYC-SIM-1"; }
            public KycActivities.NumberProof numberProof(String id, String text) { return up(proof); }
            public String numberSim(String id) { return up(simNow); }
            public KycActivities.PanCheck panCheck(KycApplication a) { return up(pans.getOrDefault(a.applicationId(), new KycActivities.PanCheck("ACTIVE", true, true))); }
            public KycActivities.Registry registryLookup(KycApplication a) { return up(new KycActivities.Registry(true, a.applicationId().startsWith("otp"), registry.getOrDefault(a.applicationId(), List.of()))); }
            public void registryFile(KycApplication a, boolean full) { up(filed.add(a.applicationId() + ":" + full)); }
            public int registryUpdates() { return up(3); }
            public void forgetIdentity(String id) { forgotten.add(id); }
            public String screen(KycApplication a) { return verdicts.getOrDefault(a.applicationId(), "NO_ALERT"); }
            public String openAccount(KycApplication a, boolean capped) { log.add("open:" + capped); return "1234567"; }
            public void freeze(String id, String why) { log.add("freeze:" + why); }
            public void release(String id) { log.add("release"); }
            public KycActivities.Ledger ledger(String id) { ledgerReads.incrementAndGet(); return books; }
            public boolean close(String id, String why) { log.add("close"); return balance == 0; }
            public void credentialReady(String offer, Map<String, Object> claims) { ready.add(claims); }
            public void stepUp(Map<String, Object> e) { events.add(e); }
            public KycActivities.MandateDecision checkMandate(KycApplication a) {
                log.add("mandate:" + a.applicationId());
                return a.closedMandate().contains("outside") ? new KycActivities.MandateDecision(false, List.of("product_interest_below_mandate"))
                        : new KycActivities.MandateDecision(true, List.of());
            }
            public void linkSignIn(String subject, String account) {
                if (subject.startsWith("0000")) throw io.temporal.failure.ApplicationFailure.newNonRetryableFailure("a staff sign-in is never linked", "sign-in-link");
                log.add("link:" + subject.substring(0, 4) + ":" + account);
            }
        });
        env.start();
    }

    @AfterEach
    void tearDown() { env.close(); }

    private KycOnboardingWorkflow start(String id, String path, boolean vcipOffered) {
        return start(id, path, vcipOffered, "Priya S");
    }

    private KycOnboardingWorkflow start(String id, String path, boolean vcipOffered, String verifiedName) {
        KycOnboardingWorkflow wf = env.getWorkflowClient().newWorkflowStub(KycOnboardingWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(KycOnboardingWorkflow.TASK_QUEUE).setWorkflowId("kyc-" + id).build());
        WorkflowClient.start(wf::run, new KycApplication(id, "cust_ref_" + id, path, vcipOffered, "acct-" + id, "offer-" + id, "Priya S", verifiedName));
        return wf;
    }

    private KycOnboardingWorkflow.State result(KycOnboardingWorkflow wf) {
        return WorkflowClient.execute(wf::state).join();
    }

    /** The events of an opening that passes every check, and what follows. */
    private static List<String> gatesThen(String... rest) {
        List<String> l = new java.util.ArrayList<>(List.of("name_match:completed", "number_check:requested", "number_check:completed", "pan_check:completed",
                "ckycr_lookup:completed", "fraud_screen:completed"));
        l.addAll(List.of(rest));
        return l;
    }

    /** Waits for a status: on a busy machine the steps before it can take longer than the clock the test moves. */
    private void reaches(KycOnboardingWorkflow wf, String status) {
        for (int i = 0; i < 10 && !status.equals(wf.state().status()); i++) env.sleep(Duration.ofMinutes(1));
        assertEquals(status, wf.state().status());
    }

    private static KycOnboardingWorkflow.State end(KycOnboardingWorkflow wf) {
        return io.temporal.client.WorkflowStub.fromTyped(wf).getResult(KycOnboardingWorkflow.State.class);
    }

    @Test
    void thePhoneProvesTheNumberFromItsOwnSim() {
        proof = new KycActivities.NumberProof("WAITING", "simA", 0);
        KycOnboardingWorkflow wf = start("num1", "CAPPED_OTP_EKYC", false);
        env.sleep(Duration.ofMinutes(1));
        assertEquals("AWAITING_NUMBER", wf.state().status());
        assertEquals(new KycOnboardingWorkflow.Message(KycPolicy.SMS_TO, KycPolicy.numberText("num1")), wf.state().message());
        proof = new KycActivities.NumberProof("OTHER_NUMBER", "simA", 0);
        wf.messageSent();
        env.sleep(Duration.ofMinutes(1));
        assertTrue(wf.state().reason().contains("another number"), wf.state().reason());
        assertTrue(log.isEmpty());
        proof = new KycActivities.NumberProof("RECEIVED", "simA", 0);
        wf.messageSent();
        reaches(wf, "CAPPED");
        assertNull(wf.state().message());
        assertEquals("", wf.state().reason());

        proof = new KycActivities.NumberProof("WAITING", "simA", 0);
        KycOnboardingWorkflow.State late = end(start("num2", "CAPPED_OTP_EKYC", false));
        assertEquals("REJECTED", late.status());
        assertNull(late.message());
        assertEquals(List.of("num2"), forgotten);
    }

    @Test
    void aFreshSimIsRefused() {
        proof = new KycActivities.NumberProof("RECEIVED", "simB", env.currentTimeMillis() - Duration.ofHours(1).toMillis());
        KycOnboardingWorkflow.State s = end(start("sim1", "FULL_KYC_VCIP", false));
        assertEquals("REJECTED", s.status());
        assertTrue(s.reason().contains("SIM"), s.reason());
        assertTrue(log.isEmpty());
        assertEquals(List.of("sim1"), forgotten);
    }

    @Test
    void aSimChangedBeforeTheAccountOpensAsksForEverythingAgain() {
        KycOnboardingWorkflow wf = start("sim2", "FULL_KYC_VCIP", false);
        env.sleep(Duration.ofMinutes(1));
        simNow = "simB";
        wf.esign(DIGEST);
        wf.vcip(new KycOnboardingWorkflow.Vcip("asha", true, ""));
        env.sleep(Duration.ofMinutes(1));
        assertEquals("AWAITING_VCIP", wf.state().status());
        assertFalse(wf.state().esigned() || wf.state().vcipDone());
        assertTrue(log.isEmpty(), "nothing opened");
        wf.esign(DIGEST);
        wf.vcip(new KycOnboardingWorkflow.Vcip("asha", true, ""));
        KycOnboardingWorkflow.State s = end(wf);
        assertEquals(List.of("ACTIVE", ""), List.of(s.status(), s.reason()));
        assertTrue(types().contains("number_check:failed"));
    }

    @Test
    void theIssuersWordOnThePanDecides() {
        pans.put("pan1", new KycActivities.PanCheck("NOT_FOUND", false, false));
        pans.put("pan2", new KycActivities.PanCheck("INACTIVE", true, true));
        pans.put("pan3", new KycActivities.PanCheck("ACTIVE", true, false));
        for (String id : List.of("pan1", "pan2", "pan3")) assertEquals("REJECTED", end(start(id, "CAPPED_OTP_EKYC", false)).status(), id);
        assertEquals(List.of("pan1", "pan2", "pan3"), forgotten);
        pans.put("pan4", new KycActivities.PanCheck("ACTIVE", false, true));
        KycOnboardingWorkflow wf = start("pan4", "CAPPED_OTP_EKYC", false);
        env.sleep(Duration.ofMinutes(1));
        assertEquals("AWAITING_REVIEW", wf.state().status());
        assertTrue(wf.state().reason().contains("another name"));
        assertTrue(log.isEmpty());
        wf.review(new KycOnboardingWorkflow.Review("asha", true, "married name"));
        env.sleep(Duration.ofMinutes(1));
        assertEquals("CAPPED", wf.state().status());
    }

    @Test
    void aPersonOpensOneOtpAccountAtAllBanksTogether() {
        KycOnboardingWorkflow.State s = end(start("otp1", "CAPPED_OTP_EKYC", false));
        assertEquals("REJECTED", s.status());
        assertTrue(s.reason().contains("video call"), s.reason());
        KycOnboardingWorkflow full = start("otp2", "FULL_KYC_VCIP", false);
        env.sleep(Duration.ofMinutes(1));
        assertEquals("AWAITING_VCIP", full.state().status());
    }

    @Test
    void eachDifferenceHasItsOwnReview() {
        registry.put("reg1", List.of("name", "date of birth"));
        verdicts.put("reg1", "ALERT");
        KycOnboardingWorkflow wf = start("reg1", "CAPPED_OTP_EKYC", false);
        env.sleep(Duration.ofMinutes(1));
        assertEquals("the KYC registry has another name and date of birth", wf.state().reason());
        wf.review(new KycOnboardingWorkflow.Review("asha", true, ""));
        env.sleep(Duration.ofMinutes(1));
        assertEquals("AWAITING_REVIEW", wf.state().status(), "the first decision does not clear the fraud alert");
        wf.review(new KycOnboardingWorkflow.Review("asha", false, ""));
        assertEquals("REJECTED", end(wf).status());
        assertTrue(log.isEmpty());
    }

    @Test
    void noAnswerIsNeverAPass() {
        outsideDown = true;
        KycOnboardingWorkflow wf = start("down1", "CAPPED_OTP_EKYC", false);
        env.sleep(Duration.ofDays(1));
        assertEquals("AWAITING_NUMBER", wf.state().status());
        outsideDown = false;
        env.sleep(Duration.ofMinutes(20));
        assertEquals("CAPPED", wf.state().status(), "asked again until it answered");

        outsideDown = true;
        KycOnboardingWorkflow.State s = end(start("down2", "CAPPED_OTP_EKYC", false));
        assertEquals("REJECTED", s.status());
        assertTrue(types().contains("outside_checks:failed"));
        assertEquals(List.of("open:true"), log);
    }

    @Test
    void theRegistrysUpdatesAreRead() {
        assertEquals(3, env.getWorkflowClient().newWorkflowStub(KycRegistryWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(KycOnboardingWorkflow.TASK_QUEUE).setWorkflowId(KycRegistryWorkflow.ID).build()).run());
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
        assertEquals(gatesThen("vcip:requested", "vcip:completed", "ckycr_filing:completed"), types());
        assertEquals(List.of("full1:true"), filed);
        assertTrue(forgotten.isEmpty());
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
        assertEquals(gatesThen("otp:completed", "upgrade_deadline:requested", "cap_breach:failed", "upgrade_deadline:completed", "ckycr_filing:completed", "ckycr_filing:completed"),
                types());
        assertEquals(List.of("cap1:false", "cap1:true"), filed, "flagged as OTP e-KYC, then as fully checked");
    }

    @Test
    void theLimitsAreCheckedAgainstTheCoresBooksDailyAndAfterADeposit() {
        KycOnboardingWorkflow wf = start("cap-books", "CAPPED_OTP_EKYC", false);
        env.sleep(Duration.ofDays(3).plusHours(1));
        assertEquals("CAPPED", wf.state().status());
        assertEquals(3, ledgerReads.get(), "once a day");
        books = new KycActivities.Ledger(60_000_00L, 150_000_00L, "2026-27");
        wf.ledgerChanged();
        env.sleep(Duration.ofMinutes(1));
        assertEquals(4, ledgerReads.get(), "a deposit is checked at once");
        assertEquals(150_000_00L, wf.state().creditsThisYearMinor());
        books = new KycActivities.Ledger(100_000_01L, 199_000_00L, "2026-27");
        env.sleep(Duration.ofDays(1));
        assertEquals("FROZEN", wf.state().status());
        assertTrue(log.contains("freeze:balance would exceed the OTP e-KYC limit"), log.toString());
        int reads = ledgerReads.get();
        env.sleep(Duration.ofDays(5));
        assertEquals(reads, ledgerReads.get(), "a frozen account is not checked again");
        wf.esign(DIGEST);
        wf.vcip(new KycOnboardingWorkflow.Vcip("asha", true, ""));
        assertEquals("ACTIVE", io.temporal.client.WorkflowStub.fromTyped(wf).getResult(KycOnboardingWorkflow.State.class).status());
        Map<String, Object> last = events.stream().filter(e -> "upgrade_deadline".equals(e.get("step"))).reduce((a, b) -> b).orElseThrow();
        assertEquals(List.of("upgrade_deadline", "asha", DIGEST), List.of(last.get("step"), last.get("officer"), last.get("document_digest")),
                "the event says who decided and what was signed");
    }

    @Test
    void cappedAccountIsClosedWhenTheYearRunsOut() {
        KycOnboardingWorkflow wf = start("cap2", "CAPPED_OTP_EKYC", false);
        env.sleep(Duration.ofDays(364));
        assertEquals("CAPPED", wf.state().status());
        env.sleep(Duration.ofDays(2));
        assertEquals("CLOSED", io.temporal.client.WorkflowStub.fromTyped(wf).getResult(KycOnboardingWorkflow.State.class).status());
        assertEquals(List.of("open:true", "close"), log);
        assertEquals(List.of("upgrade_deadline:expired", "account_closure:completed", "ckycr_filing:completed"), types().subList(types().size() - 3, types().size()));
    }

    @Test
    void anAccountWithMoneyInItIsClosedOnceTheMoneyIsPaidOut() {
        balance = 500_00;
        KycOnboardingWorkflow wf = start("cap3", "CAPPED_OTP_EKYC", false);
        env.sleep(Duration.ofDays(367));
        assertEquals("CLOSING", wf.state().status());
        wf.esign(DIGEST);                                                // too late: the year is over
        wf.vcip(new KycOnboardingWorkflow.Vcip("officer-2", true, ""));
        env.sleep(Duration.ofDays(2));
        assertEquals("CLOSING", wf.state().status());
        balance = 0;
        assertEquals("CLOSED", io.temporal.client.WorkflowStub.fromTyped(wf).getResult(KycOnboardingWorkflow.State.class).status());
        assertFalse(log.contains("release"));
    }

    @Test
    void identityDataIsAtMostThreeWorkingDaysOldAtTheCall() {
        java.time.LocalDate thursday = java.time.LocalDate.of(2026, 12, 24);
        assertTrue(KycPolicy.identityFresh(thursday, thursday));
        assertTrue(KycPolicy.identityFresh(thursday, thursday.plusDays(4)), "Friday, Saturday, Monday: Sunday does not count");
        assertFalse(KycPolicy.identityFresh(thursday, thursday.plusDays(5)));
        assertFalse(KycPolicy.identityFresh(thursday.plusDays(1), thursday), "from the future");
        assertFalse(KycPolicy.identityFresh(java.time.LocalDate.MIN, thursday));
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
        env.sleep(Duration.ofMinutes(1));
        assertEquals("AWAITING_FIRST_CREDIT", wf.state().status(), "the address is not confirmed yet");
        wf.address(new KycOnboardingWorkflow.Address("officer-1", "carrier_pigeon"));
        env.sleep(Duration.ofMinutes(1));
        assertFalse(wf.state().addressConfirmed());
        wf.address(new KycOnboardingWorkflow.Address("officer-1", "officer_visit"));
        KycOnboardingWorkflow.State s = io.temporal.client.WorkflowStub.fromTyped(wf).getResult(KycOnboardingWorkflow.State.class);
        assertEquals("ACTIVE", s.status());
        assertEquals(10_000_00L, s.balanceMinor());
        assertTrue(events.stream().filter(e -> "edd1".equals(e.get("application_id"))).allMatch(e -> "HIGH".equals(e.get("risk"))));
    }

    @Test
    void aNameThatDoesNotMatchTheVerifiedIdentityIsRefusedBeforeAnythingOpens() {
        KycOnboardingWorkflow wf = start("name1", "CAPPED_OTP_EKYC", false, "Ravi Kumar");
        KycOnboardingWorkflow.State s = io.temporal.client.WorkflowStub.fromTyped(wf).getResult(KycOnboardingWorkflow.State.class);
        assertEquals("REJECTED", s.status());
        assertTrue(s.reason().contains("name"));
        assertTrue(log.isEmpty(), "nothing opened");
        assertTrue(types().contains("name_match:failed"));
        // case, order, honorifics and initials aside, the same name passes
        KycOnboardingWorkflow ok = start("name2", "CAPPED_OTP_EKYC", false, "Smt. SHARMA, PRIYA");
        env.sleep(Duration.ofMinutes(1));
        assertEquals("CAPPED", ok.state().status(), "Priya S: S is the initial of Sharma");
    }

    @Test
    void theFraudScreenGatesTheOpening() {
        verdicts.put("fs1", "INTERDICT");
        KycOnboardingWorkflow refused = start("fs1", "CAPPED_OTP_EKYC", false);
        KycOnboardingWorkflow.State r = io.temporal.client.WorkflowStub.fromTyped(refused).getResult(KycOnboardingWorkflow.State.class);
        assertEquals("REJECTED", r.status());
        assertEquals("INTERDICT", r.screening());
        assertTrue(log.isEmpty());

        verdicts.put("fs2", "ALERT");
        KycOnboardingWorkflow wf = start("fs2", "CAPPED_OTP_EKYC", false);
        env.sleep(Duration.ofMinutes(1));
        assertEquals("AWAITING_REVIEW", wf.state().status());
        assertTrue(log.isEmpty(), "nothing opens while the alert waits");
        wf.review(new KycOnboardingWorkflow.Review("analyst-1", true, "known customer"));
        env.sleep(Duration.ofMinutes(1));
        assertEquals("CAPPED", wf.state().status());
        assertEquals(List.of("open:true"), log);

        verdicts.put("fs3", "ALERT");
        KycOnboardingWorkflow lapsed = start("fs3", "FULL_KYC_VCIP", false);
        env.sleep(KycPolicy.VCIP_WINDOW.plusDays(1));
        KycOnboardingWorkflow.State l = io.temporal.client.WorkflowStub.fromTyped(lapsed).getResult(KycOnboardingWorkflow.State.class);
        assertEquals("REJECTED", l.status());
        assertTrue(events.stream().anyMatch(e -> "fs3".equals(e.get("application_id")) && "fraud_screen".equals(e.get("step")) && "expired".equals(e.get("outcome"))));
    }

    @Test
    void namesMatchIgnoresCaseOrderHonorificsAndInitials() {
        assertTrue(KycPolicy.namesMatch("Priya Sharma", "SHARMA PRIYA"));
        assertTrue(KycPolicy.namesMatch("Smt. Priya Sharma", "priya  sharma"));
        assertTrue(KycPolicy.namesMatch("P. Sharma", "Priya Sharma"));
        assertTrue(KycPolicy.namesMatch("Priya Sharma", "Priya S"));
        assertFalse(KycPolicy.namesMatch("Priya Sharma", "Priya Verma"));
        assertFalse(KycPolicy.namesMatch("Priya", "Priya Sharma"));
        assertFalse(KycPolicy.namesMatch("P S", "Q Sharma"));
        assertFalse(KycPolicy.namesMatch(null, "Priya"));
        assertFalse(KycPolicy.namesMatch("Priya", null));
    }

    private KycOnboardingWorkflow startWithSignIn(String id, String subject) {
        KycOnboardingWorkflow wf = env.getWorkflowClient().newWorkflowStub(KycOnboardingWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(KycOnboardingWorkflow.TASK_QUEUE).setWorkflowId("kyc-" + id).build());
        WorkflowClient.start(wf::run, new KycApplication(id, "cust_ref_" + id, "CAPPED_OTP_EKYC", false, "acct-" + id, "offer-" + id, "Priya S", "Priya S", subject));
        return wf;
    }

    @Test
    void signInIsLinkedOnceTheAccountIsUsable() {
        KycOnboardingWorkflow wf = startWithSignIn("link1", "9b2e6c1a-1111-4222-8333-944455556666");
        env.sleep(Duration.ofMinutes(1));
        assertEquals("CAPPED", wf.state().status());
        assertEquals(List.of("open:true", "link:9b2e:kyc-link1"), log);
        assertTrue(types().contains("sign_in_link:completed"));
        assertEquals(1, ready.size(), "the credential is still offered");
    }

    @Test
    void aRefusedLinkIsReportedAndTheAccountStaysOpen() {
        KycOnboardingWorkflow wf = startWithSignIn("link2", "00000000-1111-4222-8333-944455556666");
        env.sleep(Duration.ofMinutes(1));
        assertEquals("CAPPED", wf.state().status());
        assertTrue(types().contains("sign_in_link:failed"));
        assertEquals(1, ready.size());
    }

    @Test
    void withoutASignInNothingIsLinked() {
        KycOnboardingWorkflow wf = start("link3", "CAPPED_OTP_EKYC", false);
        env.sleep(Duration.ofMinutes(1));
        assertEquals(List.of("open:true"), log);
        assertTrue(types().stream().noneMatch(t -> t.startsWith("sign_in_link")));
    }

    @Test
    void aadhaarLikeReferenceIsRefused() {
        KycOnboardingWorkflow wf = env.getWorkflowClient().newWorkflowStub(KycOnboardingWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(KycOnboardingWorkflow.TASK_QUEUE).setWorkflowId("kyc-bad").build());
        assertThrows(WorkflowFailedException.class, () -> wf.run(new KycApplication("bad", "x2345 6789 0123x", "FULL_KYC_VCIP", false, "a", null, null, null)));
        assertTrue(events.isEmpty());
    }

    private KycOnboardingWorkflow startByAgent(String id, String closedMandate) {
        KycOnboardingWorkflow wf = env.getWorkflowClient().newWorkflowStub(KycOnboardingWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(KycOnboardingWorkflow.TASK_QUEUE).setWorkflowId("kyc-" + id).build());
        WorkflowClient.start(wf::run, new KycApplication(id, "cust_ref_" + id, "CAPPED_OTP_EKYC", false, "acct-" + id, null, "Priya S", "Priya S",
                null, "01900000-0000-7000-8000-000000000001", closedMandate));
        return wf;
    }

    @Test
    void anAgentsOpeningInsideTheMandateGoesOn() {
        KycOnboardingWorkflow wf = startByAgent("agent1", "h.inside.s");
        env.sleep(Duration.ofMinutes(1));
        assertEquals("CAPPED", wf.state().status());
        assertEquals(List.of("mandate:agent1", "open:true"), log);
        assertEquals("mandate_check:completed", types().getFirst());
        assertEquals(gatesThen(), types().subList(1, 1 + gatesThen().size()));
    }

    @Test
    void anAgentsOpeningOutsideTheMandateIsRefusedBeforeAnythingOpens() {
        KycOnboardingWorkflow wf = startByAgent("agent2", "h.outside.s");
        KycOnboardingWorkflow.State s = io.temporal.client.WorkflowStub.fromTyped(wf).getResult(KycOnboardingWorkflow.State.class);
        assertEquals("REJECTED", s.status());
        assertTrue(s.reason().contains("product_interest_below_mandate"), s.reason());
        assertEquals(List.of("mandate:agent2"), log);
        assertEquals(List.of("mandate_check:failed"), types());
    }

    @Test
    void aCustomersOwnOpeningHasNoMandateCheck() {
        start("own1", "CAPPED_OTP_EKYC", false);
        env.sleep(Duration.ofMinutes(1));
        assertFalse(log.contains("mandate:own1"));
    }

    @Test
    void theMandateCheckKeyIsAStableUuid7() {
        String k = KycActivitiesImpl.idempotencyKey("agent1");
        assertEquals(k, KycActivitiesImpl.idempotencyKey("agent1"));
        assertTrue(k.matches("^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$"), k);
        assertTrue(KycActivitiesImpl.shortName("difme-sb-plus").matches("P[0-9A-F]{3}"));
    }

    @Test
    void financialYear() {
        assertEquals("2026-27", KycPolicy.financialYear(java.time.Instant.parse("2026-04-01T00:00:00+05:30").toEpochMilli()));
        assertEquals("2025-26", KycPolicy.financialYear(java.time.Instant.parse("2026-03-31T23:59:00+05:30").toEpochMilli()));
    }
}
