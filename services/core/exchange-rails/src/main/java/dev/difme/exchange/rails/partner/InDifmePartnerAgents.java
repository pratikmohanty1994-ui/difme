package dev.difme.exchange.rails.partner;

import dev.difme.exchange.rails.AgentCredentialPort;
import dev.difme.exchange.rails.MerchantCheckoutPort;
import dev.difme.exchange.rails.sim.SimRails;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Buying partners' agents hosted inside DIFME (closed loop): each buys with the partner's agent credential (from the
 * agent PSP when the partner approved a mandate there, the simulator otherwise) and charges it through the merchant's
 * checkout. An order asked for again (its first answer was not known yet) is answered from the first attempt: no second
 * credential, no second charge.
 */
public final class InDifmePartnerAgents implements PartnerAgentPort {
    private final SimRails rails;
    private final AtomicLong stan = new AtomicLong();
    /** Order and partner -> the token of a purchase whose outcome isn't known yet, to be confirmed with it. */
    private final Map<String, String> unsettled = new ConcurrentHashMap<>();

    public InDifmePartnerAgents(SimRails rails) { this.rails = rails; }

    @Override
    public PurchaseResult buy(PurchaseOrder o, long nowMs) {
        String order = o.instruction() + "/" + o.partnerId();
        var earlier = rails.cardCheckout().earlier(o.instruction(), o.partnerId(), o.merchantId(), o.amountMinor());
        if (earlier.isPresent()) {
            var known = earlier.get();
            String used = unsettled.remove(order);
            if (used != null) rails.agentCredentials().confirm(used, known.approved());
            return new PurchaseResult(known.responseCode(), known.rrn());
        }
        AgentCredentialPort.Token token;
        try {
            token = rails.agentCredentials().issue(new AgentCredentialPort.Instruction(o.instruction(), o.partnerId(), o.merchantId(), o.amountMinor(), o.currency()), nowMs);
        } catch (AgentCredentialPort.Refused e) {
            return new PurchaseResult(e.responseCode(), e.getMessage());   // nothing was charged: the next partner may buy
        }
        String field11 = String.format("%06d", stan.incrementAndGet() % 1_000_000);
        unsettled.put(order, token.token());
        var auth = rails.cardCheckout().authorize(new MerchantCheckoutPort.Authorization(field11, token.token(), o.merchantId(), o.amountMinor(), o.currency()), nowMs);
        unsettled.remove(order);
        rails.agentCredentials().confirm(token.token(), auth.approved());   // the partner's standing mandate counts it
        return new PurchaseResult(auth.responseCode(), auth.rrn() != null ? auth.rrn() : field11);
    }
}
