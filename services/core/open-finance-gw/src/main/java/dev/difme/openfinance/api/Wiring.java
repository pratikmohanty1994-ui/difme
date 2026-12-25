package dev.difme.openfinance.api;

import dev.difme.exchange.rails.A2AMandateRail;
import dev.difme.openfinance.core.Actions;
import dev.difme.openfinance.core.Grants;
import dev.difme.openfinance.core.Store;
import dev.difme.openfinance.core.Tables;
import dev.difme.openfinance.ports.Http;
import dev.difme.openfinance.ports.Ports;
import dev.difme.vc.hsm.HsmSigner;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.schema.Schemas;
import dev.difme.vc.store.Db;
import io.quarkus.arc.DefaultBean;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/** Composition root. */
@ApplicationScoped
public class Wiring {
    @ConfigProperty(name = "difme.of.db.url") String dbUrl;
    @ConfigProperty(name = "difme.of.db.user") String dbUser;
    @ConfigProperty(name = "difme.of.db.password") Optional<String> dbPassword;
    @ConfigProperty(name = "difme.of.db.pool") int dbPool;
    @ConfigProperty(name = "difme.of.hsm-url") String hsmUrl;
    @ConfigProperty(name = "difme.of.signing-key") String signingKey;
    @ConfigProperty(name = "difme.of.surface-url") String surfaceUrl;
    @ConfigProperty(name = "difme.of.bank-url") String bankUrl;
    @ConfigProperty(name = "difme.of.rail-url") String railUrl;
    @ConfigProperty(name = "difme.of.issuer") String issuer;
    @ConfigProperty(name = "difme.of.request-seconds") long requestSeconds;
    @ConfigProperty(name = "difme.of.code-seconds") long codeSeconds;
    @ConfigProperty(name = "difme.of.access-seconds") long accessSeconds;
    @ConfigProperty(name = "difme.of.read-days") long readDays;
    @ConfigProperty(name = "difme.of.service-days") long serviceDays;
    @ConfigProperty(name = "difme.of.sweep-seconds") long sweepSeconds;

    /** The gateway's response-signing key and the public half it publishes. */
    public interface GatewayKey {
        dev.difme.vc.jose.Signer signer();
        com.fasterxml.jackson.databind.node.ObjectNode jwk();
    }

    private final Http http = new Http();
    private final ScheduledExecutorService sweeper = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "of-sweep");
        t.setDaemon(true);
        return t;
    });

    static long now() { return System.currentTimeMillis() / 1000; }

    @Produces @Singleton
    Store store() throws java.sql.SQLException { return new Store(new Db(dbUrl, dbUser, dbPassword.orElse(""), dbPool, Tables.DDL)); }

    @Produces @Singleton @DefaultBean
    Ports.Surface surface() { return http.surface(surfaceUrl); }

    @Produces @Singleton @DefaultBean
    Ports.Accounts accounts() { return http.bank(bankUrl); }

    @Produces @Singleton @DefaultBean
    Ports.Bank services() { return http.services(bankUrl); }

    @Produces @Singleton @DefaultBean
    A2AMandateRail rail() { return http.rail(railUrl); }

    @Produces @Singleton @DefaultBean
    GatewayKey key() {
        HsmSigner s = new HsmSigner(hsmUrl, signingKey, "ES256");
        return new GatewayKey() {
            @Override public dev.difme.vc.jose.Signer signer() { return s; }
            @Override public com.fasterxml.jackson.databind.node.ObjectNode jwk() { return Jwk.fromKey(s.publicKey()); }
        };
    }

    @Produces @Singleton
    Grants grants(Store store, Ports.Surface surface, A2AMandateRail rail) {
        return new Grants(store, new Schemas(), surface, rail, new Grants.Config(issuer, requestSeconds, codeSeconds, accessSeconds, readDays, serviceDays), Wiring::now);
    }

    @Produces @Singleton
    Actions actions(Store store, Grants grants, Ports.Accounts accounts, Ports.Bank bank, A2AMandateRail rail) {
        return new Actions(store, grants, new Schemas(), accounts, bank, rail, Wiring::now);
    }

    void start(@Observes StartupEvent e, Store store, Grants grants, Actions actions) {
        sweeper.scheduleWithFixedDelay(() -> {
            try {
                store.sweep(now());
                grants.endOnRail();
                actions.sendWaiting();
            } catch (RuntimeException x) {
                Logger.getLogger(Wiring.class).warnf("sweep: %s", x.getMessage());
            }
        }, sweepSeconds, sweepSeconds, TimeUnit.SECONDS);
    }

    void stop(@Observes ShutdownEvent e, Store store) {
        sweeper.shutdownNow();
        store.db.close();
    }
}
