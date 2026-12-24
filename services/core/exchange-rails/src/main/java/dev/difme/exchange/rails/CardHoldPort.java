package dev.difme.exchange.rails;

/**
 * The buyer's card pre-authorisation behind the escrow (ADR-018, owner 2026-12-05): at execution the buyer's amount B is
 * held on the buyer's card, not taken; it is captured once the merchant dispute window (pack settlement
 * dispute_tat_days, from the delivery confirmation) has closed, and only then are the buying partner and the exchange
 * paid out of escrow. While the window is open the hold is kept alive with the scheme's zero-amount extension; if the
 * issuer declines an extension the hold is captured at once and the money waits in escrow for the window to close. A
 * hold that must not go through (nobody could buy, a dispute decided for the buyer before capture) is voided.
 *
 * <p>Each step is idempotent by the hold id (and the extension's number), so a retried step never moves money twice.
 */
public interface CardHoldPort {
    enum State { AUTHORISED, CAPTURED, VOIDED, DECLINED }

    /**
     * code: the network's answer to the last step ("00" approved; a declined extension leaves the state AUTHORISED).
     * validUntilMs: when the issuer lets the hold lapse unless extended. networkRef: the authorisation the network holds
     * now (null: holdId) — a Visa hold is kept alive by re-authorising, which is a new authorisation.
     */
    record CardHold(String holdId, String buyer, long amountMinor, long capturedMinor, State state, long createdAtMs,
                    long validUntilMs, int extensions, String code, String detail, String networkRef) {
        public CardHold(String holdId, String buyer, long amountMinor, long capturedMinor, State state, long createdAtMs,
                        long validUntilMs, int extensions, String code, String detail) {
            this(holdId, buyer, amountMinor, capturedMinor, state, createdAtMs, validUntilMs, extensions, code, detail, null);
        }
        public boolean authorised() { return state == State.AUTHORISED; }
        /** The network's id for the live authorisation. */
        public String ref() { return networkRef == null ? holdId : networkRef; }
        public boolean approved() { return "00".equals(code); }
    }

    default CardHold preAuth(String holdId, String buyer, long amountMinor, long nowMs) {
        return preAuth(holdId, buyer, amountMinor, nowMs, null);
    }

    /**
     * cardRef: the card to hold it on, as a card reference (an agent's single-use network credential, "nt:…", which the
     * card's own agent PSP issued under the mandate its holder approved); null: the buyer's card the rails are set up
     * with. It is passed on and never kept: the hold's later steps name the hold.
     */
    CardHold preAuth(String holdId, String buyer, long amountMinor, long nowMs, String cardRef);

    /**
     * Keeps a hold alive: a zero-amount pre-authorisation naming the original (Mastercard), after which the issuer
     * restarts the validity or declines; or, on a scheme without one (Visa), a re-authorisation for the full amount and,
     * once approved, the reversal of the authorisation it replaces. A declined step leaves the hold as it was.
     */
    CardHold extend(String holdId, long nowMs);

    /** Takes up to the held amount (a completion); the rest of the hold is released by the issuer. */
    CardHold capture(String holdId, long amountMinor, long nowMs);

    CardHold voidHold(String holdId, String reason);

    /** The hold, or null when there is none. */
    CardHold get(String holdId);
}
