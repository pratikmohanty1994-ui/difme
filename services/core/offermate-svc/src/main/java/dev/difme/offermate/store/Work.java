package dev.difme.offermate.store;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;

/**
 * What the service keeps about an order beyond what the shopper sees: the run it came from, the closed mandate it was
 * reserved under and, until it is reserved, the shopper's single-use approval (so a retry after a crash presents the
 * same one). The address is kept as its id; it is unsealed only for the moment it is handed to whoever buys the item
 * (the winning partner's agent, or the store).
 *
 * <p>{@code productId} is the store's own id for what is bought, or {@code productUrl} its page when the shopper gave a link
 * (or, for a partner's purchase the store pays for, its tracked page: {@code Referrals.partnerLink}).
 * An own-card order also keeps the mandate the agent PSP holds on the shopper's card and,
 * when the PSP asked the cardholder to approve the purchase itself, that approval's id. {@code standing}: the card
 * mandate is the budget's, for many purchases, so an order that fails never cancels it.
 * {@code cardCredentialRef}: the credential the card mandate gave for an exchange purchase's hold, which is given back
 * if the purchase fails.
 * {@code attribution}: what the store is told about who sent the buyer (ADR-046), fixed when the order is made so that
 * every retry of its checkout is the same request; null when nothing is said.
 * {@code account}: a recharge's or bill's number, sealed for its shopper and run; null for everything else.
 */
public record Work(String runId, String allowanceId, String closedMandateId, String closedJws, String eventJws, String deviceEat, String addressId,
                   String cardRef, String merchant, long amountMinor, boolean released, String productId, String cardMandateId, String cardApprovalId,
                   boolean standing, Map<String, String> attribution, String cardCredentialRef, String productUrl, Long cardFormAtMs, String account) {
    private static final ObjectMapper JSON = new ObjectMapper();

    /** What this order holds of allowance {@code id}'s budget: its amount until the reservation is given back. */
    public long heldAgainst(String id) {
        return !released && allowanceId.equals(id) ? amountMinor : 0;
    }

    /** Once reserved, the approval is spent: it is not kept any longer than it is needed. */
    public Work reserved() {
        return new Work(runId, allowanceId, closedMandateId, closedJws, null, null, addressId, cardRef, merchant, amountMinor, released, productId,
                cardMandateId, cardApprovalId, standing, attribution, cardCredentialRef, productUrl, cardFormAtMs, account);
    }

    public Work releasedNow() {
        return new Work(runId, allowanceId, closedMandateId, closedJws, eventJws, deviceEat, addressId, cardRef, merchant, amountMinor, true, productId,
                cardMandateId, cardApprovalId, standing, attribution, cardCredentialRef, productUrl, cardFormAtMs, account);
    }

    public Work withCardMandate(String id) {
        return new Work(runId, allowanceId, closedMandateId, closedJws, eventJws, deviceEat, addressId, cardRef, merchant, amountMinor, released, productId,
                id, null, false, attribution, cardCredentialRef, productUrl, cardFormAtMs, account);
    }

    public Work withCardApproval(String id) {
        return new Work(runId, allowanceId, closedMandateId, closedJws, eventJws, deviceEat, addressId, cardRef, merchant, amountMinor, released, productId,
                cardMandateId, id, standing, attribution, cardCredentialRef, productUrl, cardFormAtMs, account);
    }

    public Work withCardCredential(String ref) {
        return new Work(runId, allowanceId, closedMandateId, closedJws, eventJws, deviceEat, addressId, cardRef, merchant, amountMinor, released, productId,
                cardMandateId, cardApprovalId, standing, attribution, ref, productUrl, cardFormAtMs, account);
    }

    /** The agent's browser is about to pay with this credential: written first, so that no restart ever pays again. */
    public Work withCardForm(String ref, long atMs) {
        return new Work(runId, allowanceId, closedMandateId, closedJws, eventJws, deviceEat, addressId, cardRef, merchant, amountMinor, released, productId,
                cardMandateId, cardApprovalId, standing, attribution, ref, productUrl, atMs, account);
    }

    public String write() {
        try {
            return JSON.writeValueAsString(this);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    public static Work read(String s) {
        try {
            return JSON.readValue(s, Work.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("order work record unreadable", e);
        }
    }
}
