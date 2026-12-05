package dev.difme.exchange.rails.partner;

import dev.difme.exchange.rails.AgentCredentialPort;
import dev.difme.exchange.rails.MerchantCheckoutPort;
import dev.difme.exchange.rails.sim.SimRails;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Buying partners' agents hosted inside DIFME (closed loop): each buys with the partner's agent credential (from the
 * agent PSP when the partner approved a mandate there, the simulator otherwise) and charges it through the merchant's
 * checkout. What OME used to do inline, now behind {@link PartnerAgentPort}.
 */
public final class InDifmePartnerAgents implements PartnerAgentPort {
    private final SimRails rails;
    private final AtomicLong stan = new AtomicLong();

    public InDifmePartnerAgents(SimRails rails) { this.rails = rails; }

    @Override
    public PurchaseResult buy(PurchaseOrder o, long nowMs) {
        var token = rails.agentCredentials().issue(new AgentCredentialPort.Instruction(o.instruction(), o.partnerId(), o.merchantId(), o.amountMinor(), o.currency()), nowMs);
        String field11 = String.format("%06d", stan.incrementAndGet() % 1_000_000);
        var auth = rails.cardCheckout().authorize(new MerchantCheckoutPort.Authorization(field11, token.token(), o.merchantId(), o.amountMinor(), o.currency()), nowMs);
        rails.agentCredentials().confirm(token.token(), auth.approved());   // the partner's standing mandate counts it
        return new PurchaseResult(auth.responseCode(), auth.rrn() != null ? auth.rrn() : field11);
    }
}
