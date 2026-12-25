package dev.difme.offermate.api;

import dev.difme.offermate.agent.Allowances;
import dev.difme.offermate.agent.Bills;
import dev.difme.offermate.agent.Cashbacks;
import dev.difme.offermate.agent.Catalogue;
import dev.difme.offermate.agent.Context;
import dev.difme.offermate.agent.Orders;
import dev.difme.offermate.agent.Partners;
import dev.difme.offermate.agent.Purchases;
import dev.difme.offermate.agent.LiveOffers;
import dev.difme.offermate.agent.Networks;
import dev.difme.offermate.agent.People;
import dev.difme.offermate.agent.Referrals;
import dev.difme.offermate.agent.Runs;
import dev.difme.offermate.ports.Clients;
import dev.difme.offermate.ports.OpenFinance;
import dev.difme.offermate.ports.Ports;
import dev.difme.offermate.store.Db;
import dev.difme.offermate.store.Store;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Disposes;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;
import java.sql.SQLException;
import java.util.Optional;
import java.util.function.LongSupplier;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Builds the agent from configuration; the ports and the clock are default beans, so tests can put their own in place.
 * The agent's parts are plain (final) classes and records, so they are singletons: no client proxy is needed.
 */
@ApplicationScoped
public class Wiring {
    @ConfigProperty(name = "difme.offermate.db.url") String dbUrl;
    @ConfigProperty(name = "difme.offermate.db.user") String dbUser;
    @ConfigProperty(name = "difme.offermate.db.password") Optional<String> dbPassword;
    @ConfigProperty(name = "difme.offermate.db.pool", defaultValue = "6") int dbPool;
    @ConfigProperty(name = "difme.offermate.front-door-url") String frontDoorUrl;
    @ConfigProperty(name = "difme.offermate.exchange-url") String exchangeUrl;
    @ConfigProperty(name = "difme.offermate.vc-url") String vcUrl;
    @ConfigProperty(name = "difme.offermate.hsm-url") String hsmUrl;
    @ConfigProperty(name = "difme.offermate.agent-psp-url") String agentPspUrl;
    @ConfigProperty(name = "difme.offermate.agent-psp-token") Optional<String> agentPspToken;
    @ConfigProperty(name = "difme.offermate.agent-psp-agent-id") Optional<String> agentPspAgentId;
    @ConfigProperty(name = "difme.offermate.agent-psp-agent-key") Optional<String> agentPspAgentKey;
    @ConfigProperty(name = "difme.offermate.network-url") String networkUrl;
    @ConfigProperty(name = "difme.offermate.partner-agent-url") String partnerAgentUrl;
    @ConfigProperty(name = "difme.offermate.partner-agent-token") Optional<String> partnerAgentToken;
    @ConfigProperty(name = "difme.offermate.checkout-browser-url") String checkoutBrowserUrl;
    @ConfigProperty(name = "difme.offermate.keys.agent") String agentKey;
    @ConfigProperty(name = "difme.offermate.keys.web") String webKey;
    @ConfigProperty(name = "difme.offermate.keys.address") String addressKey;
    @ConfigProperty(name = "difme.offermate.keys.subject") String subjectKey;
    @ConfigProperty(name = "difme.offermate.platform-did") String platformDid;
    @ConfigProperty(name = "difme.offermate.status-uri") String statusUri;
    @ConfigProperty(name = "difme.offermate.status-size") int statusSize;
    @ConfigProperty(name = "difme.offermate.agent-workload") String agentWorkload;
    @ConfigProperty(name = "difme.offermate.postback-keys") Optional<String> postbackKeys;
    @ConfigProperty(name = "difme.offermate.postback-networks") Optional<String> postbackNetworks;
    @ConfigProperty(name = "difme.offermate.offers-url") Optional<String> offersUrl;
    @ConfigProperty(name = "difme.offermate.cashback.payout-url") Optional<String> payoutUrl;
    @ConfigProperty(name = "difme.offermate.cashback.year-max-minor") long cashbackYearMax;
    @ConfigProperty(name = "difme.offermate.bills.engine-url") Optional<String> billsUrl;
    @ConfigProperty(name = "difme.offermate.bills.bank-url") Optional<String> bankUrl;
    @ConfigProperty(name = "difme.offermate.bills.bank-issuer") String bankIssuer;
    @ConfigProperty(name = "difme.offermate.bills.client-id") String bankClient;
    @ConfigProperty(name = "difme.offermate.bills.return-uri") String bankReturn;
    @ConfigProperty(name = "difme.offermate.dev-cluster") boolean devCluster;

    @Produces
    @Singleton
    Db db() throws SQLException {
        return new Db(dbUrl, dbUser, dbPassword.orElse(""), dbPool);
    }

    void close(@Disposes Db db) {
        db.close();
    }

    @Produces
    @Singleton
    @DefaultBean
    LongSupplier clock() {
        return System::currentTimeMillis;
    }

    @Produces
    @Singleton
    LiveOffers liveOffers(LongSupplier clock) {
        return new LiveOffers(clock);
    }

    @Produces
    @Singleton
    @DefaultBean
    Ports.OfferFeed offerFeed() {
        return offersUrl.filter(u -> !u.isBlank()).map(Clients::offerFeed).orElse(() -> null);
    }

    @Produces
    @Singleton
    @DefaultBean
    Ports.FrontDoor frontDoor() {
        return Clients.frontDoor(frontDoorUrl);
    }

    @Produces
    @Singleton
    @DefaultBean
    Ports.Exchange exchange() {
        return Clients.exchange(exchangeUrl);
    }

    @Produces
    @Singleton
    @DefaultBean
    Ports.Mandates mandates() {
        return Clients.mandates(vcUrl);
    }

    @Produces
    @Singleton
    @DefaultBean
    Ports.Keys keys() {
        return Clients.keys(hsmUrl, agentKey, webKey, addressKey, subjectKey);
    }

    @Produces
    @Singleton
    @DefaultBean
    Ports.AgentPsp agentPsp() {
        return Clients.agentPsp(agentPspUrl, agentPspToken.orElse(""));
    }

    @Produces
    @Singleton
    @DefaultBean
    Ports.CardAgent cardAgent(Ports.Keys keys) {
        return Clients.cardAgent(agentPspUrl, keys, agentPspAgentId.orElse(""), agentPspAgentKey.orElse(""), agentPspToken.orElse(""));
    }

    @Produces
    @Singleton
    @DefaultBean
    Ports.Verifier verifier() {
        return Clients.verifier(vcUrl);
    }

    @Produces
    @Singleton
    @DefaultBean
    Ports.PartnerAgents partnerAgents() {
        return Clients.partnerAgents(partnerAgentUrl, partnerAgentToken.orElse(""), agentPspToken.orElse(""));
    }

    @Produces
    @Singleton
    @DefaultBean
    Ports.Stores stores(Ports.Keys keys, Ports.CardAgent cardAgent) {
        return Clients.stores(keys, networkUrl, cardAgent::agentId);
    }

    @Produces
    @Singleton
    @DefaultBean
    Ports.Browser browser() {
        return Clients.browser(checkoutBrowserUrl);
    }

    @Produces
    @Singleton
    Store store(Db db) {
        return new Store(db);
    }

    @Produces
    @Singleton
    Catalogue catalogue(Store store, LiveOffers live, LongSupplier clock) {
        return new Catalogue(store, live, clock);
    }

    @Produces
    @Singleton
    Context context(Store store, Catalogue catalogue, Ports.FrontDoor frontDoor, Ports.Exchange exchange, Ports.Mandates mandates, Ports.Keys keys,
                    Ports.AgentPsp agentPsp, Ports.CardAgent cardAgent, Ports.Stores stores, Ports.Browser browser, Ports.Verifier verifier,
                    Ports.PartnerAgents partnerAgents, LongSupplier clock) {
        return new Context(store, catalogue, frontDoor, exchange, mandates, keys, agentPsp, cardAgent, stores, browser, verifier, partnerAgents,
                new Context.Config(platformDid, statusUri, statusSize, agentWorkload, devCluster), clock);
    }

    @Produces
    @Singleton
    People people(Context x) {
        return new People(x);
    }

    @Produces
    @Singleton
    Allowances allowances(Context x, People people) {
        return new Allowances(x, people);
    }

    @Produces
    @Singleton
    Partners partners(Context x, People people) {
        return new Partners(x, people);
    }

    @Produces
    @Singleton
    Purchases purchases(Context x, People people, Orders orders) {
        return new Purchases(x, people, orders);
    }

    @Produces
    @Singleton
    Referrals referrals(Store store, Catalogue catalogue, LongSupplier clock) {
        return new Referrals(store, catalogue, new Networks(postbackKeys.orElse(""), postbackNetworks.orElse("")), clock);
    }

    @Produces
    @Singleton
    Cashbacks cashbacks(Context x, Instance<Ports.Payouts> rail) {
        String url = payoutUrl.orElse("").strip();
        return new Cashbacks(x, rail.isResolvable() ? rail.get() : url.isEmpty() ? null : Clients.payouts(url), cashbackYearMax);
    }

    /** Bills need both the engine and the bank; without either they are off. */
    @Produces
    @Singleton
    Bills bills(Context x, Instance<Ports.Billing> billing, Instance<Ports.Bank> bank, Ports.Stores stores, Ports.Keys keys, LongSupplier clock) {
        String engine = billsUrl.orElse("").strip(), gateway = bankUrl.orElse("").strip();
        if (billing.isResolvable() && bank.isResolvable()) return new Bills(x, billing.get(), bank.get());
        if (engine.isEmpty() || gateway.isEmpty()) return new Bills(x, null, null);
        return new Bills(x, Clients.billing(engine, keys, stores::identify), new OpenFinance(gateway, bankIssuer, bankClient, bankReturn, keys, clock));
    }

    @Produces
    @Singleton
    Orders orders(Context x, People people, Referrals referrals) {
        return new Orders(x, people, referrals);
    }

    @Produces
    @Singleton
    Runs runs(Context x, Allowances allowances, People people, Orders orders) {
        return new Runs(x, allowances, people, orders);
    }
}
