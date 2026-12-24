package dev.difme.offermate.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import dev.difme.offermate.jose.Jose;
import dev.difme.offermate.ports.Ports;
import dev.difme.offermate.store.Store;
import java.io.IOException;
import java.util.function.LongSupplier;

/** What every part of the agent works with: the store, the catalogue, the ports, the settings and the clock. */
public record Context(Store store, Catalogue catalogue, Ports.FrontDoor frontDoor, Ports.Exchange exchange, Ports.Mandates mandates,
                      Ports.Keys keys, Ports.AgentPsp agentPsp, Ports.CardAgent cardAgent, Ports.Stores stores, Ports.Browser browser, Ports.Verifier verifier,
                      Ports.PartnerAgents partnerAgents, Config cfg, LongSupplier clock) {

    /**
     * platformDid, statusUri, statusSize: vc-mandate-svc's platform principal and the status list open mandates name.
     * agentWorkload: this service's SPIFFE ID, the agent principal. devCluster: the store and carrier are simulators.
     */
    public record Config(String platformDid, String statusUri, int statusSize, String agentWorkload, boolean devCluster) {}

    public static final String PACK = "fr01-buy";
    /** The counterparty of an exchange purchase's closed mandate: the FR-01 exchange, which holds the money in escrow. */
    public static final String COUNTERPARTY = "exchange:fr01-buy";
    /** The counterparty of a closed mandate the agent pays with the shopper's own card: a UCP store, through the agent PSP. */
    public static final String OWN_CARD = "store:ucp";
    public static final String PURCHASE = "https://schemas.difme.local/difme.action.purchase.v1.json";

    public long now() {
        return clock.getAsLong();
    }

    public String json(Object o) {
        try {
            return Jose.JSON.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    public <T> T read(String s, Class<T> type) {
        try {
            return Jose.JSON.readValue(s, type);
        } catch (IOException e) {
            throw new IllegalStateException("stored " + type.getSimpleName() + " unreadable", e);
        }
    }

    public void notify(String sub, String text) {
        store.notice(sub, Ids.uuid7(now()), text, now());
    }
}
