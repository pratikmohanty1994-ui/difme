package dev.difme.exchange.rails;

import java.util.List;

/**
 * Agent-initiated account-to-account mandates (ADR-040 C3), one port for every rail that can carry them: a recurring
 * mandate with variable amounts, limited per payment, per period and in total, and a single block debited in parts whose
 * total is conserved ({@code settled + released + remaining = blocked}, TLA+ {@code ReserveBlockConservation}).
 *
 * <p>An instruction is refused with only the limit's name, settled, or held: a hold ({@code STEP_UP_REQUIRED}, Tazama
 * rule D05) settles only after the customer confirms it on the trusted surface, and is refused when nobody does. The
 * agent asks {@link #headroom} before it plans. Creating a mandate and deciding a hold are the customer's acts: the
 * caller has verified a trusted-surface event for each before it calls here.
 *
 * <p>Every step is idempotent by the caller's id; the same id with other terms is a {@link Conflict}.
 */
public interface A2AMandateRail {
    enum Kind { RECURRING, BLOCK }

    /** Who decides that an instruction runs: the customer each time; identical ones run; whatever fits the policy runs. */
    enum Mode { AUTHORISED, USER_CONSENTED, AUTONOMOUS }

    enum State { ACTIVE, REVOKED, EXPIRED }

    enum Outcome { SETTLED, HELD, REFUSED }

    /** periodMinor, count, period (day, week, month) and totalMinor belong to RECURRING; a block has none of them (0, null). */
    record Limits(long perPaymentMinor, long perPeriodMinor, int periodCount, String period, long totalMinor) {}

    /** What the customer signed. owner and payee are opaque references, never an account or identity number. */
    record Terms(String mandateId, Kind kind, Mode mode, String owner, String agent, String payee, String category, String currency,
                 Limits limits, long blockMinor, long notBeforeS, long notAfterS) {}

    record Mandate(Terms terms, State state, long settledMinor, long releasedMinor, long remainingMinor, Long lastUsedS, boolean simulated) {}

    record Order(String instructionId, String mandateId, long amountMinor, String payee, String category, String agent, String device) {}

    /** limit names why it was refused (null otherwise); holdUntilS is set while HELD. */
    record Instruction(Order order, Outcome outcome, String limit, long atS, Long holdUntilS, boolean simulated) {}

    /** The most the agent may still ask for: in one payment now, in this period, in total. Never the account's balance. */
    record Headroom(String mandateId, State state, long nextPaymentMinor, long periodMinor, int periodInstructions, long totalMinor, boolean simulated) {}

    Mandate create(Terms terms);

    /** null when there is no such mandate. */
    Mandate get(String mandateId);

    List<Mandate> list(String owner);

    Headroom headroom(String mandateId);

    Instruction instruct(Order order);

    Instruction decide(String mandateId, String instructionId, boolean approve);

    List<Instruction> instructions(String mandateId);

    Mandate revoke(String mandateId);

    /** The rail did not take the request: its terms are invalid. */
    final class Invalid extends RuntimeException {
        public Invalid(String m) { super(m); }
    }

    /** The id was used for something else, or a hold is no longer waiting. */
    final class Conflict extends RuntimeException {
        public Conflict(String m) { super(m); }
    }

    final class NotFound extends RuntimeException {
        public NotFound(String m) { super(m); }
    }

    /** No answer: the step may or may not have happened; repeat it with the same id. */
    final class Unavailable extends RuntimeException {
        public Unavailable(String m, Throwable cause) { super(m, cause); }
    }
}
