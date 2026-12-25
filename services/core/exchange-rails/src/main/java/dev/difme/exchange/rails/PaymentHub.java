package dev.difme.exchange.rails;

/**
 * The exchange's way to the real rails, i.e. the PSP (card payments) and the core banking system (escrow accounts):
 * Mifos PH-EE (exchange-svc's PhEePaymentHub; the interim Temporal payment hub was retired, D3). Every call carries the caller's id; repeating it returns the first
 * result and moves no money twice.
 */
public interface PaymentHub {
    /** status: SETTLED, REFUNDED, DONE, DECLINED, INSUFFICIENT_FUNDS, REJECTED, FAILED. detail: the reason or reference. */
    record Outcome(String status, String detail) {}

    /** A buying partner's card on file (test cards on the scheme simulator). Never logged. */
    /** ref: the configuration key the card came from ("42", "*"); PH-EE's card flows carry only this, never the PAN. */
    record CardOnFile(String pan, String expiryMonth, String expiryYear, String cvc, String ref) {
        public CardOnFile(String pan, String expiryMonth, String expiryYear, String cvc) { this(pan, expiryMonth, expiryYear, cvc, null); }
        @Override public String toString() { return "CardOnFile[****]"; }
    }

    /**
     * The hub has not said yet how a payment ended: it may still go through. Never a decline: whoever asked must ask again
     * with the same id, which finds the first attempt, and must not let anybody else pay meanwhile.
     */
    final class Unfinished extends RuntimeException {
        public Unfinished(String message) { super(message); }
        public Unfinished(String message, Throwable cause) { super(message, cause); }
    }

    /**
     * How a card payment asked for earlier under this id ended; null when none was started. Throws {@link Unfinished} while
     * it runs or when the hub can't tell.
     */
    default Outcome cardPayment(String paymentId, String merchant, long amountMinor) { return null; }

    /** Money arriving from outside DIFME's books into a named CBS account. */
    Outcome deposit(String id, String account, long amountMinor);

    Outcome transfer(String id, String from, String to, long amountMinor, String note);

    Outcome payCard(String paymentId, String merchant, long amountMinor, CardOnFile card);

    Outcome refundCard(String refundId, String paymentId, String merchant, long amountMinor, String reason);

    /**
     * One step on the buyer's card hold behind the escrow (ADR-018): action preauth, extend, capture or void on the PSP
     * payment paymentId; stepId names the step (a retry finds the first). status: AUTHORISED, EXTENDED, CAPTURED, VOIDED,
     * DECLINED or FAILED; detail "code: reason" on a decline.
     */
    default Outcome holdCard(String stepId, String paymentId, String action, long amountMinor, CardOnFile card, String reason) {
        return new Outcome("FAILED", "05: card holds are not served by this hub");
    }

    /**
     * Authorises the full amount again as paymentId, merchant-initiated, naming the buyer's own first authorisation
     * (originalPaymentId) to the network: a Visa hold about to lapse before shipment. Status as for a preauth.
     */
    default Outcome reauthoriseCard(String stepId, String paymentId, String originalPaymentId, long amountMinor, CardOnFile card) {
        return new Outcome("FAILED", "05: card holds are not served by this hub");
    }
}
