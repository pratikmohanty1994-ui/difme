package dev.difme.aa.api;

import dev.difme.aa.core.Classes;
import dev.difme.aa.core.Consents;
import dev.difme.aa.core.Parties;
import dev.difme.aa.core.Receipts;
import dev.difme.aa.core.Runs;
import dev.difme.aa.core.Tables;
import dev.difme.aa.ports.Http;
import dev.difme.aa.ports.Ports;
import dev.difme.vc.hsm.HsmData;
import dev.difme.vc.hsm.HsmSigner;
import dev.difme.vc.jose.Signer;
import dev.difme.vc.schema.Schemas;
import dev.difme.vc.store.Db;
import io.quarkus.arc.DefaultBean;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/** Composition root. */
@ApplicationScoped
public class Wiring {
    @ConfigProperty(name = "difme.aa.db.url") String dbUrl;
    @ConfigProperty(name = "difme.aa.db.user") String dbUser;
    @ConfigProperty(name = "difme.aa.db.password") Optional<String> dbPassword;
    @ConfigProperty(name = "difme.aa.db.pool") int dbPool;
    @ConfigProperty(name = "difme.aa.hsm-url") String hsmUrl;
    @ConfigProperty(name = "difme.aa.receipt-key") String receiptKey;
    @ConfigProperty(name = "difme.aa.data-key") String dataKey;
    @ConfigProperty(name = "difme.aa.verifier-hsm-url") Optional<String> verifierHsmUrl;
    @ConfigProperty(name = "difme.aa.surface-url") String surfaceUrl;
    @ConfigProperty(name = "difme.aa.issuer") String issuer;
    @ConfigProperty(name = "difme.aa.sweep-seconds") long sweepSeconds;
    @ConfigProperty(name = "difme.aa.action-seconds") long actionSeconds;

    private final Http http = new Http();
    private final ScheduledExecutorService sweeper = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "aa-sweep");
        t.setDaemon(true);
        return t;
    });

    static long now() { return System.currentTimeMillis() / 1000; }

    @Produces @Singleton
    Db db() throws java.sql.SQLException { return new Db(dbUrl, dbUser, dbPassword.orElse(""), dbPool, Tables.DDL); }

    @Produces @Singleton @DefaultBean
    Ports.Surface surface() { return http.surface(surfaceUrl); }

    @Produces @Singleton @DefaultBean
    Ports.Tools tools() { return http.tools(); }

    @Produces @Singleton @DefaultBean
    Ports.Keys keys() {
        HsmSigner sign = new HsmSigner(hsmUrl, receiptKey, "ES256"), data = new HsmSigner(hsmUrl, dataKey);
        HsmData module = new HsmData(hsmUrl);
        HsmSigner verifier = verifierHsmUrl.filter(u -> !u.isBlank()).map(u -> new HsmSigner(u, "verifier-receipt", "ES256")).orElse(null); // its certificate only
        return new Ports.Keys() {
            @Override public Signer signer() { return sign; }
            @Override public PublicKey signingKey() { return sign.publicKey(); }
            @Override public String dataKid() { return dataKey; }
            /** For a decryption key the module publishes the bare public key (SubjectPublicKeyInfo), not a certificate. */
            @Override public PublicKey dataKey() {
                try {
                    return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(data.certificate()));
                } catch (GeneralSecurityException e) {
                    throw new IllegalStateException("security module: unreadable public key " + dataKey, e);
                }
            }
            @Override public byte[] unwrap(byte[] wrapped) { return module.unwrap(dataKey, wrapped); }
            @Override public PublicKey verifier() { return verifier == null ? null : verifier.publicKey(); }
        };
    }

    @Produces @Singleton
    Parties parties(Db db) { return new Parties(db, issuer, Wiring::now); }

    @Produces @Singleton
    Classes classes(Db db, Ports.Keys keys) { return new Classes(db, new Schemas(), keys, issuer, Wiring::now); }

    @Produces @Singleton
    Receipts receipts(Ports.Keys keys) { return new Receipts(keys, issuer, Wiring::now); }

    @Produces @Singleton
    Consents consents(Db db, Ports.Keys keys, Ports.Surface surface, Receipts receipts) { return new Consents(db, new Schemas(), keys, surface, receipts, Wiring::now); }

    @Produces @Singleton
    Runs runs(Db db, Consents consents, Receipts receipts, Ports.Tools tools) { return new Runs(db, consents, receipts, tools, actionSeconds, Wiring::now); }

    void start(@Observes StartupEvent e, Parties parties, Consents consents, Runs runs) {
        sweeper.scheduleWithFixedDelay(() -> {
            for (Runnable r : List.<Runnable>of(runs::sweep, consents::sweep, parties::sweep)) {
                try {
                    r.run();
                } catch (RuntimeException x) { // one that fails must not keep data past its time through the others
                    Logger.getLogger(Wiring.class).warnf("sweep: %s", x.getMessage());
                }
            }
        }, sweepSeconds, sweepSeconds, TimeUnit.SECONDS);
    }

    void stop(@Observes ShutdownEvent e, Db db) {
        sweeper.shutdownNow();
        db.close();
    }
}
