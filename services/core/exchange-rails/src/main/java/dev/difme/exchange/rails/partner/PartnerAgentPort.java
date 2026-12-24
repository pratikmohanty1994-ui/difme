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

    /**
     * What to buy, given by the buyer's agent with the address: the items as the store knows them, and the discount codes
     * {@code amountMinor} already counts on (UCP discounts.codes). Without the codes the store would ask for more than that.
     */
    record Basket(List<Item> items, List<String> discountCodes) {
        /** The store's own product id, or the product's page when only that is known. */
        public record Item(String id, String url, int quantity) {
            boolean valid() {
                return quantity >= 1 && quantity <= 99 && (id != null || url != null) && (id == null || id.matches("[\\x21-\\x7e]{1,128}"))
                        && (url == null || url.matches("https://[\\x21-\\x7e]{1,2000}"));
            }
        }

        public boolean valid() {
            return items != null && !items.isEmpty() && items.size() <= 20 && items.stream().allMatch(i -> i != null && i.valid())
                    && (discountCodes == null || discountCodes.size() <= 5
                    && discountCodes.stream().allMatch(c -> c != null && c.matches("[A-Za-z0-9_-]{1,40}")));
        }
    }

    /** One purchase for one partner (the winner, or a backup on failover); {@code basket} is null when none was given. */
    record PurchaseOrder(UUID instruction, long auctionId, long partnerId, String merchantId, long amountMinor, String currency, ShipTo shipTo,
                         Basket basket) {}

    /** ISO 8583 field 39 style: "00" bought; anything else a decline the failover accounts for. */
    record PurchaseResult(String responseCode, String reference) {
        public boolean bought() { return "00".equals(responseCode); }
    }

    PurchaseResult buy(PurchaseOrder order, long nowMs);
}
