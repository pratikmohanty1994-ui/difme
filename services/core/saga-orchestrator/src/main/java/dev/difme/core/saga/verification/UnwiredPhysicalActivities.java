package dev.difme.core.saga.verification;

import dev.difme.core.common.process.PhysicalVerificationActivities;
import dev.difme.core.common.process.PhysicalVerificationWorkflow;
import io.temporal.failure.ApplicationFailure;

/**
 * Tier 4 is built as schema and saga only (ADR-037): no metrology appraiser, adjudicator or escrow call sits behind
 * the saga yet. Each activity fails without retrying, so a Tier 4 task started today stops visibly at its first
 * step instead of settling or slashing on nothing.
 */
public class UnwiredPhysicalActivities implements PhysicalVerificationActivities {
    private static ApplicationFailure unwired(String step) {
        return ApplicationFailure.newNonRetryableFailure("Tier 4 " + step + " is not wired (ADR-037: schema and saga only)", "tier4-not-wired");
    }

    @Override public Appraisal appraise(String taskId, String evidenceDigest, String inspectionDigest) { throw unwired("appraisal"); }
    @Override public boolean adjudicate(String taskId, PhysicalVerificationWorkflow.Challenge challenge) { throw unwired("adjudication"); }
    @Override public void settle(String taskId) { throw unwired("settlement"); }
    @Override public void slash(String taskId, String witnessDigest, String reason) { throw unwired("slashing"); }
    @Override public void refund(String taskId, String reason) { throw unwired("refund"); }
}
