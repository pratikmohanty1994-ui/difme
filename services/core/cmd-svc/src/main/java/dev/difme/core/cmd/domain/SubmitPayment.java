package dev.difme.core.cmd.domain;

import dev.difme.core.common.Money;
import java.util.UUID;

/** @param edge the device's own fraud score, only when the attestation verifier vouched for the device; else null */
public record SubmitPayment(UUID idempotencyKey, UUID debitAccountId, UUID creditAccountId, Money amount,
                            String channel, EdgeScore edge, String targetBank) {
    /** A score (0..1, higher = riskier) computed on an attested device by a named model. */
    public record EdgeScore(String deviceId, double score, String model) {}
}
