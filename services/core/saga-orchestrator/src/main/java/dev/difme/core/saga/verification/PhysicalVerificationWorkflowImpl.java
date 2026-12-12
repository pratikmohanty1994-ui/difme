package dev.difme.core.saga.verification;

import dev.difme.core.common.process.PhysicalVerificationActivities;
import dev.difme.core.common.process.PhysicalVerificationWorkflow;
import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ApplicationFailure;
import io.temporal.workflow.Workflow;
import java.time.Duration;
import java.util.regex.Pattern;

/**
 * The Tier 4 saga (ADR-037): evidence and inspection, appraisal, the bonded challenge window, then exactly one of
 * settle, slash or refund. Only the first well-formed evidence, inspection and in-window challenge count; anything else
 * a signal carries is ignored, because a signal cannot be refused back to its sender.
 */
public class PhysicalVerificationWorkflowImpl implements PhysicalVerificationWorkflow {
    private static final Pattern SHA256 = Pattern.compile("[A-Za-z0-9_-]{43}");
    /** The longest evidence deadline or challenge window a TaskSpec may set: 180 days. */
    static final long MAX_SECONDS = 180L * 24 * 3600;

    private final PhysicalVerificationActivities acts = Workflow.newActivityStub(PhysicalVerificationActivities.class, ActivityOptions.newBuilder()
            .setTaskQueue(PhysicalVerificationActivities.TASK_QUEUE).setStartToCloseTimeout(Duration.ofMinutes(5))
            .setRetryOptions(RetryOptions.newBuilder().setInitialInterval(Duration.ofSeconds(1)).setBackoffCoefficient(2.0)
                    .setMaximumInterval(Duration.ofMinutes(10)).setMaximumAttempts(50).build()).build());

    private String status = "AWAITING_EVIDENCE", evidence = "", inspection = "", reason = "";
    private long windowCloses;
    private boolean windowOpen;
    private Challenge challenge;

    @Override
    public State run(Start s) {
        if (s == null || s.taskId() == null || s.taskId().isBlank() || s.specDigest() == null || !SHA256.matcher(s.specDigest()).matches()
                || s.evidenceDeadlineS() <= 0 || s.evidenceDeadlineS() > MAX_SECONDS || s.challengeWindowS() < 0 || s.challengeWindowS() > MAX_SECONDS)
            throw ApplicationFailure.newNonRetryableFailure("task id, spec digest, evidence deadline (1 s to 180 days) and challenge window (0 to 180 days)", "invalid-start");
        boolean arrived = Workflow.await(Duration.ofSeconds(s.evidenceDeadlineS()), () -> !evidence.isEmpty() && !inspection.isEmpty());
        if (!arrived) {
            reason = evidence.isEmpty() ? "no evidence by the deadline" : "no inspection by the deadline";
            acts.refund(s.taskId(), reason);
            return end("REFUNDED");
        }
        status = "APPRAISING";
        PhysicalVerificationActivities.Appraisal a = acts.appraise(s.taskId(), evidence, inspection);
        if (!a.conforms()) {
            reason = "does not conform: " + a.reason();
            acts.slash(s.taskId(), evidence, reason);
            return end("SLASHED");
        }
        status = "CHALLENGE_WINDOW";
        windowCloses = Workflow.currentTimeMillis() + s.challengeWindowS() * 1000;
        windowOpen = true;
        boolean challenged = s.challengeWindowS() > 0 && Workflow.await(Duration.ofSeconds(s.challengeWindowS()), () -> challenge != null);
        windowOpen = false;
        if (challenged) {
            status = "ADJUDICATING";
            if (acts.adjudicate(s.taskId(), challenge)) {
                reason = "counter-evidence upheld";
                acts.slash(s.taskId(), challenge.counterEvidenceDigest(), reason);
                return end("SLASHED");
            }
            reason = "counter-evidence not upheld";
        }
        acts.settle(s.taskId());
        return end("SETTLED");
    }

    private State end(String outcome) {
        status = outcome;
        return state();
    }

    @Override
    public void evidence(String digest) {
        if (evidence.isEmpty() && digest != null && SHA256.matcher(digest).matches()) evidence = digest;
    }

    @Override
    public void inspection(String digest) {
        if (inspection.isEmpty() && digest != null && SHA256.matcher(digest).matches()) inspection = digest;
    }

    @Override
    public void challenge(Challenge c) {
        if (windowOpen && challenge == null && c != null && c.challenger() != null && !c.challenger().isBlank() && c.bondRef() != null
                && !c.bondRef().isBlank() && c.counterEvidenceDigest() != null && SHA256.matcher(c.counterEvidenceDigest()).matches())
            challenge = c;
    }

    @Override
    public State state() {
        return new State(status, evidence, inspection, windowCloses, challenge == null ? "" : challenge.counterEvidenceDigest(), reason);
    }
}
