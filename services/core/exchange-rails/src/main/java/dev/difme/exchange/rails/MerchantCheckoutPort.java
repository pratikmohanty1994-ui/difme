package dev.difme.exchange.rails;

/** Merchant PSP checkout: ISO 8583 0100 authorisation request, 0110 response (jPOS in production, ADR-018). */
public interface MerchantCheckoutPort {
    /** 0100: stan is the systems trace audit number (field 11), unique per attempt. */
    record Authorization(String stan, String token, String merchantId, long amountMinor, String currency) {}

    /** 0110: field 39 response code, field 38 approval code, field 37 retrieval reference number. */
    record Response(String stan, String responseCode, String approvalCode, String rrn) {
        public boolean approved() { return Iso8583.APPROVED.equals(responseCode); }
    }

    /** Throws {@link PaymentHub.Unfinished} when it isn't known yet whether the purchase went through. */
    Response authorize(Authorization request, long nowMs);

    /**
     * The answer to a purchase this partner already attempted for this instruction, so that asking again never buys twice;
     * empty when there was none. Throws {@link PaymentHub.Unfinished} while it is not known.
     */
    default java.util.Optional<Response> earlier(java.util.UUID instruction, long partnerId, String merchantId, long amountMinor) {
        return java.util.Optional.empty();
    }

    /**
     * True when an approval is also the merchant's presentment of the partner's card (a sale: authorisation and
     * clearing together); false when the merchant authorises now and presents later, at shipment. The exchange
     * presents the buyer's card as soon as the merchant presents the partner's (ADR-018, owner 2026-12-06).
     */
    default boolean presentsWithAuthorisation() { return true; }

    /** 0400 reversal of an approved authorisation (e.g. a later leg failed); idempotent. */
    void reverse(String rrn);
}
