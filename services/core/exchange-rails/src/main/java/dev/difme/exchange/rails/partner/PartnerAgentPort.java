package dev.difme.exchange.rails.partner;

import java.util.List;
import java.util.UUID;

/**
 * OME's side of the buying partner's agent (consumer domain, ADR-030 6b). Once an auction is awarded, OME hands the
 * winning partner's agent one purchase order: buy at this merchant, for at most this amount, and ship to the shopper.
 * The agent buys with its own credentials (its own key and mandate at its agent PSP, or the partner's card) and answers
 * with the outcome. OME never holds the partner agent's credentials.
 *
 * <p>Closed loop (today): the agents run inside DIFME ({@link InDifmePartnerAgents}). Open loop: a partner runs its agent
 * outside DIFME and registers its URL ({@link HttpPartnerAgents}); the order and the answer are the same.
 */
public interface PartnerAgentPort {
    /**
     * The shopper's delivery address, given by the buyer's agent (producer domain) when it asks OME to carry out the
     * award, and passed only to the partner that buys. Not part of any mandate. W3C Payment Request ContactAddress fields.
     */
    record ShipTo(String recipient, List<String> addressLine, String city, String region, String postalCode, String country, String phone) {
        public boolean valid() {
            return recipient != null && !recipient.isBlank() && addressLine != null && !addressLine.isEmpty() && !addressLine.get(0).isBlank()
                    && city != null && !city.isBlank() && postalCode != null && !postalCode.isBlank() && country != null && country.length() == 2;
        }
    }

    /** One purchase for one partner (the winner, or a backup on failover). */
    record PurchaseOrder(UUID instruction, long auctionId, long partnerId, String merchantId, long amountMinor, String currency, ShipTo shipTo) {}

    /** ISO 8583 field 39 style: "00" bought; anything else a decline the failover accounts for. */
    record PurchaseResult(String responseCode, String reference) {
        public boolean bought() { return "00".equals(responseCode); }
    }

    PurchaseResult buy(PurchaseOrder order, long nowMs);
}
