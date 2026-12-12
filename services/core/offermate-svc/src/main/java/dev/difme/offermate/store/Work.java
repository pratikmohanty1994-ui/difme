package dev.difme.offermate.store;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * What the service keeps about an order beyond what the shopper sees: the run it came from, the closed mandate it was
 * reserved under and,
 * until it is reserved, the shopper's single-use approval (so a retry after a crash presents the same one). The
 * address is kept as its id; it is unsealed only for the moment it is handed to the winning partner's agent.
 */
public record Work(String runId, String allowanceId, String closedMandateId, String closedJws, String eventJws, String deviceEat, String addressId,
                   String cardRef, String merchant, long amountMinor, boolean released) {
    private static final ObjectMapper JSON = new ObjectMapper();

    /** What this order holds of allowance {@code id}'s budget: its amount until the reservation is given back. */
    public long heldAgainst(String id) {
        return !released && allowanceId.equals(id) ? amountMinor : 0;
    }

    /** Once reserved, the approval is spent: it is not kept any longer than it is needed. */
    public Work reserved() {
        return new Work(runId, allowanceId, closedMandateId, closedJws, null, null, addressId, cardRef, merchant, amountMinor, released);
    }

    public Work releasedNow() {
        return new Work(runId, allowanceId, closedMandateId, closedJws, eventJws, deviceEat, addressId, cardRef, merchant, amountMinor, true);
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
