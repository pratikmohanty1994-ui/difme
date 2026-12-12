package dev.difme.core.saga.verification;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.difme.core.common.process.PhysicalVerificationActivities;
import dev.difme.core.common.process.PhysicalVerificationWorkflow;
import dev.difme.core.common.process.PhysicalVerificationWorkflow.Challenge;
import dev.difme.core.common.process.PhysicalVerificationWorkflow.Start;
import dev.difme.core.common.process.PhysicalVerificationWorkflow.State;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowFailedException;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.testing.TestWorkflowEnvironment;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class PhysicalVerificationWorkflowTest {
    private static final String TASK = "019b1a2c-3d4e-7f00-8a00-0123456789ab";
    private static final String SPEC = "q7mX2iDqgO8vC0rQyP3m1k5d9xEaP0b6y4mTt2oVw3s";
    private static final String EVIDENCE = "E".repeat(43), INSPECTION = "I".repeat(43), COUNTER = "C".repeat(43);
    private static final long DAY = 86_400;

    private final List<String> log = new CopyOnWriteArrayList<>();
    private TestWorkflowEnvironment env;

    private PhysicalVerificationWorkflow start(boolean conforms, boolean upheld, Start s) {
        env = TestWorkflowEnvironment.newInstance();
        env.newWorker(PhysicalVerificationWorkflow.TASK_QUEUE).registerWorkflowImplementationTypes(PhysicalVerificationWorkflowImpl.class);
        env.newWorker(PhysicalVerificationActivities.TASK_QUEUE).registerActivitiesImplementations(new PhysicalVerificationActivities() {
            public Appraisal appraise(String t, String e, String i) { log.add("appraise:" + e.charAt(0) + i.charAt(0)); return new Appraisal(conforms, conforms ? "" : "bore-1 out of tolerance"); }
            public boolean adjudicate(String t, Challenge c) { log.add("adjudicate:" + c.challenger()); return upheld; }
            public void settle(String t) { log.add("settle"); }
            public void slash(String t, String w, String r) { log.add("slash:" + w.charAt(0)); }
            public void refund(String t, String r) { log.add("refund:" + r); }
        });
        env.start();
        PhysicalVerificationWorkflow wf = env.getWorkflowClient().newWorkflowStub(PhysicalVerificationWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(PhysicalVerificationWorkflow.TASK_QUEUE).setWorkflowId("tier4-" + TASK).build());
        WorkflowClient.start(wf::run, s);
        return wf;
    }

    private State result(PhysicalVerificationWorkflow wf) {
        return WorkflowStub.fromTyped(wf).getResult(State.class);
    }

    @AfterEach
    void close() {
        if (env != null) env.close();
    }

    @Test
    void aConformingPartSettlesOnceTheChallengeWindowClosesUnchallenged() {
        PhysicalVerificationWorkflow wf = start(true, false, new Start(TASK, SPEC, 7 * DAY, 3 * DAY));
        wf.evidence(EVIDENCE);
        wf.evidence("F".repeat(43));   // only the first counts
        wf.inspection(INSPECTION);
        env.sleep(Duration.ofDays(1));
        assertEquals("CHALLENGE_WINDOW", wf.state().status());
        env.sleep(Duration.ofDays(2).plusMinutes(1));
        State s = result(wf);
        assertEquals("SETTLED", s.status());
        assertEquals(EVIDENCE, s.evidenceDigest());
        assertEquals(List.of("appraise:EI", "settle"), log);
    }

    @Test
    void upheldCounterEvidenceSlashesTheProviderWithItAsTheWitness() {
        PhysicalVerificationWorkflow wf = start(true, true, new Start(TASK, SPEC, 7 * DAY, 3 * DAY));
        wf.evidence(EVIDENCE);
        wf.inspection(INSPECTION);
        env.sleep(Duration.ofHours(1));
        wf.challenge(new Challenge("agent:9", "not-a-digest", "bond-1"));   // ignored: malformed
        wf.challenge(new Challenge("agent:7", COUNTER, "bond-2"));
        State s = result(wf);
        assertEquals("SLASHED", s.status());
        assertEquals(COUNTER, s.challengeDigest());
        assertEquals(List.of("appraise:EI", "adjudicate:agent:7", "slash:C"), log);
    }

    @Test
    void counterEvidenceNotUpheldStillSettles() {
        PhysicalVerificationWorkflow wf = start(true, false, new Start(TASK, SPEC, 7 * DAY, 3 * DAY));
        wf.evidence(EVIDENCE);
        wf.inspection(INSPECTION);
        env.sleep(Duration.ofHours(1));
        wf.challenge(new Challenge("agent:7", COUNTER, "bond-2"));
        assertEquals("SETTLED", result(wf).status());
        assertEquals(List.of("appraise:EI", "adjudicate:agent:7", "settle"), log);
    }

    @Test
    void aPartOutOfToleranceIsSlashedWithTheEvidenceAsTheWitness() {
        PhysicalVerificationWorkflow wf = start(false, false, new Start(TASK, SPEC, 7 * DAY, 3 * DAY));
        wf.evidence(EVIDENCE);
        wf.inspection(INSPECTION);
        State s = result(wf);
        assertEquals("SLASHED", s.status());
        assertTrue(s.reason().contains("bore-1"), s.reason());
        assertEquals(List.of("appraise:EI", "slash:E"), log);
    }

    @Test
    void noInspectionByTheDeadlineRefundsTheBuyer() {
        PhysicalVerificationWorkflow wf = start(true, false, new Start(TASK, SPEC, 2 * DAY, 3 * DAY));
        wf.evidence(EVIDENCE);
        env.sleep(Duration.ofDays(2).plusMinutes(1));
        assertEquals("REFUNDED", result(wf).status());
        assertEquals(List.of("refund:no inspection by the deadline"), log);
    }

    @Test
    void aChallengeBeforeTheWindowOpensDoesNotCount() {
        PhysicalVerificationWorkflow wf = start(true, true, new Start(TASK, SPEC, 7 * DAY, 0));
        wf.challenge(new Challenge("agent:7", COUNTER, "bond-2"));
        wf.evidence(EVIDENCE);
        wf.inspection(INSPECTION);
        State s = result(wf);
        assertEquals("SETTLED", s.status());
        assertEquals("", s.challengeDigest());
        assertEquals(List.of("appraise:EI", "settle"), log);
    }

    @Test
    void anInvalidStartIsRefused() {
        PhysicalVerificationWorkflow wf = start(true, false, new Start(TASK, "short", 7 * DAY, 3 * DAY));
        assertThrows(WorkflowFailedException.class, () -> result(wf));
        assertEquals(List.of(), log);
    }
}
