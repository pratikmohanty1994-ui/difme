package dev.difme.core.common.process;

import io.temporal.activity.ActivityInterface;

/**
 * What the Tier 4 saga asks of the outside world. ADR-037 builds Tier 4 as schema and saga only: these are the seams
 * a metrology appraiser, an adjudicator and the exchange's escrow plug into.
 */
@ActivityInterface
public interface PhysicalVerificationActivities {
    String TASK_QUEUE = "physical-verification-activities";

    /** Whether the evidence shows the part within every tolerance, and why not when it does not. */
    record Appraisal(boolean conforms, String reason) {}

    /** Measurements against the tolerances, each instrument log's signature and calibration, the inspector's credential. */
    Appraisal appraise(String taskId, String evidenceDigest, String inspectionDigest);

    /** Whether the challenger's counter-evidence is upheld against the provider. */
    boolean adjudicate(String taskId, PhysicalVerificationWorkflow.Challenge challenge);

    /** Releases the escrow to the provider. */
    void settle(String taskId);

    /** Slashes the provider's bond, with the digest of what proves the fault. */
    void slash(String taskId, String witnessDigest, String reason);

    /** Returns the escrow to the buyer. */
    void refund(String taskId, String reason);
}
