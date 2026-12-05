package dev.difme.exchange.rails;

/**
 * Payment-aggregator escrow (RBI-licensed PA in production): buyer funds are held, then released to payees or
 * refunded. Conservation: released + refunded never exceeds held, and every operation is idempotent by its id.
 */
public interface EscrowPort {
    /**
     * PENDING_CAPTURE: the buyer's amount is held on the buyer's card (a pre-authorisation, {@link CardHoldPort}), not yet
     * in escrow: nothing can be released, and a refund only lowers what will be captured. {@link #fund} moves it to HELD
     * once the card is captured.
     */
    enum State { HELD, PARTLY_RELEASED, SETTLED, REFUNDED, PENDING_CAPTURE }

    record Hold(String holdId, String payer, long heldMinor, long releasedMinor, long refundedMinor, State state) {
        public long remainingMinor() { return heldMinor - releasedMinor - refundedMinor; }
    }

    Hold hold(String holdId, String payer, long amountMinor);

    /** A hold backed by the buyer's card pre-authorisation: recorded now, funded when the card is captured. */
    default Hold holdPending(String holdId, String payer, long amountMinor) {
        throw new UnsupportedOperationException("this escrow does not take card-backed holds");
    }

    /** The card was captured: what remains of a PENDING_CAPTURE hold arrives into escrow (HELD). Idempotent. */
    default Hold fund(String holdId) {
        throw new UnsupportedOperationException("this escrow does not take card-backed holds");
    }

    /** Releases part of the hold to a payee; releaseId makes retries safe. */
    Hold release(String holdId, String releaseId, String payee, long amountMinor);

    /** Refunds whatever remains to the payer. */
    Hold refund(String holdId);

    /** Refunds part of what remains to the payer (a partial return); refundId makes retries safe. */
    Hold refund(String holdId, String refundId, long amountMinor);

    Hold get(String holdId);
}
