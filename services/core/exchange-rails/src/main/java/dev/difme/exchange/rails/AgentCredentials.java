package dev.difme.exchange.rails;

import java.util.Optional;

/**
 * The agentic credentials a merchant checkout redeems (ADR-030): the instruction behind a token and, when the credential
 * is a real network token from the agent PSP, the card data to charge (token, expiry, one-time cryptogram) in place of
 * the partner's card on file.
 */
public interface AgentCredentials extends AgentCredentialPort {
    Optional<Instruction> instructionOf(String token);

    /** The network credential to charge, or empty for a simulated token (the partner's card on file is charged). */
    default Optional<PaymentHub.CardOnFile> networkCard(String token) { return Optional.empty(); }

    /** The purchase's outcome, reported back to whoever issued the credential (a standing mandate counts it). */
    default void confirm(String token, boolean approved) {}
}
