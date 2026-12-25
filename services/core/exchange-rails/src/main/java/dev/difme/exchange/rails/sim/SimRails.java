package dev.difme.exchange.rails.sim;

import dev.difme.exchange.rails.AgentCredentialPort;
import dev.difme.exchange.rails.EscrowPort;
import dev.difme.exchange.rails.MerchantCheckoutPort;
import dev.difme.exchange.rails.PaymentHub;
import dev.difme.exchange.rails.hub.HubBuyerCard;
import dev.difme.exchange.rails.hub.HubCheckout;
import dev.difme.exchange.rails.hub.HubMirror;
import java.util.Map;
import java.util.function.Consumer;
import dev.difme.exchange.rails.RailId;
import dev.difme.exchange.rails.RailRegistry;
import dev.difme.exchange.rails.StablecoinPort;
import dev.difme.exchange.rails.UpiReservePort;

/** A registry with a simulator on every rail: what dev, tests and the verification clusters run. */
public final class SimRails {
    public final SimAgentCredential credentials = new SimAgentCredential();
    public final SimMerchantCheckout checkout = new SimMerchantCheckout(credentials);
    public final SimEscrow escrow = new SimEscrow();
    public final SimUpiReserve upi = new SimUpiReserve();
    public final SimStablecoin stablecoin = new SimStablecoin();
    public final SimProviders providers = new SimProviders();
    /** The buyers' card holds behind the escrow (ADR-018): a simulated card until {@link #useHub}; validity 30 days. */
    public final SimBuyerCard buyerCard = new SimBuyerCard();
    public final dev.difme.exchange.rails.CardHolds cardHolds = new dev.difme.exchange.rails.CardHolds(buyerCard, 30L * 86_400_000L);
    public final RailRegistry registry = new RailRegistry()
            .register(RailId.CARD_AGENT_CREDENTIAL, AgentCredentialPort.class, credentials)
            .register(RailId.MERCHANT_PSP_CHECKOUT, MerchantCheckoutPort.class, checkout)
            .register(RailId.AGENT_PA_ESCROW, EscrowPort.class, escrow)
            .register(RailId.UPI_RESERVE_PAY, UpiReservePort.class, upi)
            .register(RailId.STABLECOIN, StablecoinPort.class, stablecoin)
            .register(RailId.PA_ESCROW, EscrowPort.class, escrow);

    {   // every service-vertical provider rail is served by the provider simulator
        for (RailId r : RailId.values())
            if (r.ordinal() >= RailId.TRAVEL_BOOKING_API.ordinal() && r != RailId.PA_ESCROW) registry.register(r, dev.difme.exchange.rails.ProviderPort.class, providers);
    }

    private volatile MerchantCheckoutPort cardCheckout = checkout;
    private volatile HubMirror mirror, aggregator;
    private volatile dev.difme.exchange.rails.AgentCredentials agentCredentials = credentials;
    private PaymentHub hub;
    private Map<Long, PaymentHub.CardOnFile> partnerCards;

    /** Where agent credentials come from: the simulator, or DIFME's agent PSP after {@link #useAgentPsp} (ADR-030). */
    public dev.difme.exchange.rails.AgentCredentials agentCredentials() { return agentCredentials; }

    /** Agent credentials from the agent PSP for partners with a mandate there (the simulator for the others). */
    public synchronized void useAgentPsp(dev.difme.exchange.rails.AgentCredentials c) {
        agentCredentials = c;
        if (hub != null) cardCheckout = new HubCheckout(c, hub, partnerCards);
    }

    /** The checkout that charges the winning partner's card: the simulator, or the real rails after {@link #useHub}. */
    public MerchantCheckoutPort cardCheckout() { return cardCheckout; }

    /** Escrow bookings on the core banking system, or null with the simulator only. */
    public HubMirror cbsMirror() { return mirror; }

    /** Escrow movements at the payment aggregator, or null without one. */
    public HubMirror aggregator() { return aggregator; }

    /** The payment aggregator that keeps the escrow's money (ADR-042): told of every movement from now on. */
    public synchronized void useAggregator(HubMirror.Books books, Consumer<String> log) {
        if (aggregator != null) aggregator.close();
        aggregator = new HubMirror("aggregator", books, log);
        tell();
    }

    private void tell() {
        escrow.mirrorTo(java.util.stream.Stream.of(aggregator, mirror).filter(java.util.Objects::nonNull).toArray(SimEscrow.Mirror[]::new));
    }

    /** Whether every set of books outside the exchange holds an escrow movement ("rel-<hold>-<release>", …). */
    public boolean settled(String moveId) {
        return (mirror == null || mirror.settled(moveId)) && (aggregator == null || aggregator.settled(moveId));
    }

    /**
     * Switches card payments to the real rails through the payment hub and books every escrow movement on the core
     * banking system. Agent credentials and the escrow ledger stay here.
     */
    public synchronized void useHub(PaymentHub hub, Map<Long, PaymentHub.CardOnFile> partnerCards, Consumer<String> log) {
        useHub(hub, partnerCards, Map.of(), log);
    }

    /** {@code partyAccounts}: see {@link HubMirror#HubMirror(PaymentHub, Map, Consumer)}. */
    public synchronized void useHub(PaymentHub hub, Map<Long, PaymentHub.CardOnFile> partnerCards, Map<String, String> partyAccounts, Consumer<String> log) {
        if (mirror != null) mirror.close();
        mirror = new HubMirror(hub, partyAccounts, log);
        tell();
        this.hub = hub;
        this.partnerCards = partnerCards;
        cardCheckout = new HubCheckout(agentCredentials, hub, partnerCards);
        // the buyer's card (reference "buyer" in the rails worker's cards on file; the PAN never comes here)
        cardHolds.useCard(new HubBuyerCard(hub, new PaymentHub.CardOnFile(null, null, null, null, "buyer")));
    }
}
