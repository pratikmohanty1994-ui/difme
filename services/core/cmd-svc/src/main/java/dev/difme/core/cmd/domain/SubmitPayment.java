package dev.difme.core.cmd.domain;

import dev.difme.core.common.Money;
import java.util.UUID;

/**
 * @param fundedFrom the ledger account that pays when that is not the debited one: a phone's reserve (ADR-016); else null
 * @param edge the device's own fraud score, only when the attestation verifier vouched for the device; else null
 */
public record SubmitPayment(UUID idempotencyKey, UUID debitAccountId, UUID creditAccountId, Money amount,
                            String channel, EdgeScore edge, String targetBank, UUID fundedFrom) {
    /** A score (0..1, higher = riskier) computed on an attested device by a named model.
     *  mayRefuse: the bank trusts the model enough to refuse a payment for it; any other score only informs. */
    public record EdgeScore(String deviceId, double score, String model, boolean mayRefuse) {}
}
