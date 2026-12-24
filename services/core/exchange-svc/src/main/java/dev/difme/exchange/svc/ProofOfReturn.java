package dev.difme.exchange.svc;

import java.security.PublicKey;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * FR-01 proof of return: the store's credit note, Ed25519-signed over its canonical JSON (signature field excluded) by
 * the key registered for the store, like the invoice in {@link ProofOfDelivery}. Only the store that was paid can say
 * that the goods are back; a buyer's word never moves money. It must be for exactly the returned share of the principal
 * A, which is what the store refunds to the buying partner's card.
 */
public final class ProofOfReturn {
    private ProofOfReturn() {}

    public record CreditNote(String creditNoteId, String merchantId, long auctionId, long amountMinor, String currency,
                             long receivedAtMs, String signature) {
        Map<String, Object> signed() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("creditNoteId", creditNoteId); m.put("merchantId", merchantId); m.put("auctionId", auctionId);
            m.put("amountMinor", amountMinor); m.put("currency", currency); m.put("receivedAtMs", receivedAtMs);
            return m;
        }
    }

    /** Problems found; empty means the store has confirmed the return. */
    public static List<String> check(CreditNote n, long auctionId, String paidMerchant, long refundMinor, Map<String, PublicKey> keys) {
        if (n == null) return List.of("a credit note is required");
        List<String> problems = new ArrayList<>();
        if (n.creditNoteId() == null || n.creditNoteId().isBlank()) problems.add("credit note id missing");
        if (n.auctionId() != auctionId) problems.add("credit note is for another auction");
        if (!paidMerchant.equals(n.merchantId())) problems.add("credit note merchant " + n.merchantId() + " is not the merchant paid (" + paidMerchant + ")");
        if (n.amountMinor() != refundMinor) problems.add("credit note amount " + n.amountMinor() + " differs from the returned share of the principal " + refundMinor);
        if (!"INR".equals(n.currency())) problems.add("credit note currency must be INR");
        if (!ProofOfDelivery.verifies(keys.get("merchant:" + n.merchantId()), n.signed(), n.signature())) {
            problems.add("credit note signature does not verify against merchant:" + n.merchantId());
        }
        return problems;
    }
}
