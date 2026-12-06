package dev.difme.vc.api;

import dev.difme.vc.hsm.HsmSigner;
import dev.difme.vc.mandate.Mandates;
import dev.difme.vc.schema.Schemas;
import dev.difme.vc.store.Db;
import dev.difme.vc.surface.EatAppraiser;
import dev.difme.vc.surface.SurfaceEvents;
import jakarta.enterprise.inject.Disposes;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/** CDI wiring of the plain-Java core (store, schemas, surface events, mandates, the issuer signer). */
@Singleton
public class Wiring {
    @ConfigProperty(name = "difme.vc.db.url") String dbUrl;
    @ConfigProperty(name = "difme.vc.db.user") String dbUser;
    @ConfigProperty(name = "difme.vc.db.password") java.util.Optional<String> dbPassword;
    @ConfigProperty(name = "difme.vc.db.pool", defaultValue = "8") int dbPool;
    @ConfigProperty(name = "difme.vc.hsm-url") String hsmUrl;
    @ConfigProperty(name = "difme.vc.signing-key") String signingKey;
    @ConfigProperty(name = "difme.vc.public-base") String publicBase;
    @ConfigProperty(name = "difme.vc.platform-did") String platformDid;
    @ConfigProperty(name = "difme.vc.status-list-id", defaultValue = "1") int statusListId;
    @ConfigProperty(name = "difme.vc.status-list-size") int statusListSize;
    @ConfigProperty(name = "difme.vc.surface-event-max-age", defaultValue = "300") long surfaceMaxAge;

    @Produces @Singleton
    Db db() throws java.sql.SQLException { return new Db(dbUrl, dbUser, dbPassword.orElse(""), dbPool); }

    void close(@Disposes Db db) { db.close(); }

    @Produces @Singleton
    Schemas schemas() { return new Schemas(); }

    /** The issuer's signer (also injected as a plain {@link dev.difme.vc.jose.Signer}). */
    @Produces @Singleton
    HsmSigner signer() { return new HsmSigner(hsmUrl, signingKey); }

    @Produces @Singleton
    SurfaceEvents surface(EatAppraiser eat) { return new SurfaceEvents(eat, surfaceMaxAge); }

    @Produces @Singleton
    Mandates mandates(Db db, Schemas schemas, SurfaceEvents surface) {
        return new Mandates(db, schemas, surface, () -> System.currentTimeMillis() / 1000,
                new Mandates.Config(platformDid, publicBase, statusListId, statusListSize, 60));
    }
}
