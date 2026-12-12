package dev.difme.core.common.process;

import io.temporal.workflow.QueryMethod;
import io.temporal.workflow.SignalMethod;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

/**
 * ADR-037 Tier 4, the physical oracle, as a Temporal saga. The evidence (a {@code difme.verification.physical.v1}
 * document: tolerances, measurements with signed instrument logs, an accredited inspector's credential) and the
 * inspection arrive as signals; they are appraised; a conforming deliverable then waits out the TaskSpec's bonded
 * challenge window ({@code verification.challenge_window_s}) before the escrow is released. Counter-evidence that the
 * adjudicator upholds slashes the provider; a deliverable that does not conform is slashed at once; no evidence by the
 * deadline refunds the buyer. Workflow id = "tier4-" + task id. Only digests travel through the workflow.
 */
@WorkflowInterface
public interface PhysicalVerificationWorkflow {
    String TASK_QUEUE = "physical-verification";

    /** A task under Tier 4: its spec digest, the evidence deadline and the challenge window, in seconds. */
    record Start(String taskId, String specDigest, long evidenceDeadlineS, long challengeWindowS) {}

    /** Counter-evidence against a conforming deliverable, from a bonded challenger. */
    record Challenge(String challenger, String counterEvidenceDigest, String bondRef) {}

    /**
     * Where the saga is: AWAITING_EVIDENCE, APPRAISING, CHALLENGE_WINDOW, ADJUDICATING, then SETTLED, SLASHED or
     * REFUNDED. {@code windowClosesEpochMs} is 0 until the window opens.
     */
    record State(String status, String evidenceDigest, String inspectionDigest, long windowClosesEpochMs, String challengeDigest, String reason) {}

    @WorkflowMethod
    State run(Start start);

    /** base64url SHA-256 of the JCS of the provider's difme.verification.physical.v1 document. */
    @SignalMethod
    void evidence(String evidenceDigest);

    /** base64url SHA-256 of the inspector's credential as presented. */
    @SignalMethod
    void inspection(String credentialDigest);

    @SignalMethod
    void challenge(Challenge challenge);

    @QueryMethod
    State state();
}
