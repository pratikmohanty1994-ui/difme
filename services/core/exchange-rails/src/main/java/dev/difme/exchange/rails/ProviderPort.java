package dev.difme.exchange.rails;

import java.util.Map;

/**
 * Service verticals (ADR-020, FR-02..FR-09): the awarded provider gets the order on the vertical's rail — a booking, a
 * build, a listing, a securities order, a lease, a compute job, a custody instruction, a verification. The answer is an
 * ISO 8583-style response code ("00" accepted; anything else a decline the failover handles, FR-15). Fulfilment is
 * proven later by the parties' signed attestations, not by this call.
 */
public interface ProviderPort {
    record Order(String pack, long requestId, long providerId, long amountMinor, String currency, Map<String, Object> spec) {}

    String order(Order o);
}
