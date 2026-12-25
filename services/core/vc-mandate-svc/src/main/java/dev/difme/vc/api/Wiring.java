package dev.difme.vc.api;

import dev.difme.vc.esign.Esign;
import dev.difme.vc.esign.MockEsp;
import dev.difme.vc.hsm.HsmData;
import dev.difme.vc.hsm.HsmSigner;
import dev.difme.vc.ovse.CompositeTrust;
import dev.difme.vc.ovse.HttpTrust;
import dev.difme.vc.ovse.IssuerTrust;
import dev.difme.vc.ovse.Ovse;
import dev.difme.vc.ovse.SandboxTrust;
import dev.difme.vc.uidai.Sandbox;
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
    Db db() throws java.sql.SQLException { return new Db(dbUrl, dbUser, dbPassword.orElse(""), dbPool, dev.difme.vc.store.VcSchema.DDL); }

    void close(@Disposes Db db) { db.close(); }

    @Produces @Singleton
    Schemas schemas() { return new Schemas(); }

    /** The issuer's signer (also injected as a plain {@link dev.difme.vc.jose.Signer}). */
    @Produces @Singleton
    HsmSigner signer() { return new HsmSigner(hsmUrl, signingKey); }

    // ---- UIDAI sandbox and OVSE (Phase 1.5, ADR-034 §§7-9) ----
    @ConfigProperty(name = "difme.uidai.sandbox.enabled", defaultValue = "false") boolean sandboxEnabled;
    @ConfigProperty(name = "difme.uidai.sandbox.issuer", defaultValue = "https://uidai-sandbox.difme.local") String sandboxIssuer;
    @ConfigProperty(name = "difme.uidai.sandbox.status-base", defaultValue = "https://uidai-sandbox.difme.local/uidai-sandbox") String sandboxStatusBase;
    @ConfigProperty(name = "difme.uidai.sandbox.signing-key", defaultValue = "uidai-sandbox") String sandboxKey;
    @ConfigProperty(name = "difme.ovse.verifier-id", defaultValue = "https://vc.difme.local/ovse") String ovseVerifierId;
    /** Issuers trusted over HTTP: "iss=jwksUrl" pairs separated by spaces or commas (none by default). */
    @ConfigProperty(name = "difme.ovse.trusted-issuers") java.util.Optional<String> ovseTrusted;
    @ConfigProperty(name = "difme.ovse.subject-key", defaultValue = "ovse-subject") String ovseSubjectKey;
    @ConfigProperty(name = "difme.ovse.claims-key", defaultValue = "ovse-claims") String ovseClaimsKey;

    /** The in-process UIDAI sandbox, or none (CDI needs a bean either way). */
    public record SandboxRef(Sandbox sandbox) {}

    @Produces @Singleton
    SandboxRef sandbox(Db db) {
        if (!sandboxEnabled) return new SandboxRef(null);
        HsmSigner es = new HsmSigner(hsmUrl, sandboxKey, "ES256");
        return new SandboxRef(new Sandbox(db, es, es::publicKey, es::certificate, () -> System.currentTimeMillis() / 1000,
                new Sandbox.Config(sandboxIssuer, sandboxStatusBase)));
    }

    @Produces @Singleton
    Ovse ovse(Db db, SandboxRef ref, HsmSigner platform) {
        java.util.Map<String, String> jwks = new java.util.LinkedHashMap<>();
        for (String pair : ovseTrusted.orElse("").split("[\\s,]+")) {
            int eq = pair.indexOf('=');
            if (eq > 0) jwks.put(pair.substring(0, eq), pair.substring(eq + 1));
        }
        IssuerTrust http = new HttpTrust(jwks, java.util.Set.of(sandboxIssuer), 300);
        IssuerTrust trust = ref.sandbox() == null ? http : new CompositeTrust(new SandboxTrust(ref.sandbox()), http);
        HsmData data = new HsmData(hsmUrl);
        Ovse.Keys keys = new Ovse.Keys() {
            public byte[] subjectMac(byte[] d) { return data.hmac(ovseSubjectKey, d); }
            public byte[] seal(byte[] pt, byte[] aad) { return data.encrypt(ovseClaimsKey, pt, aad); }
        };
        return new Ovse(db, trust, keys, platform, () -> System.currentTimeMillis() / 1000, new Ovse.Config(ovseVerifierId, 60, 300));
    }

    @ConfigProperty(name = "difme.vc.request-key", defaultValue = "vp-request") String requestKey;

    /** OpenID4VP 1.0 requests in front of the OVSE checks (ADR-039), signed by their own key in the security module. */
    @Produces @Singleton
    dev.difme.vc.ovse.Oid4vp oid4vp(Db db, Ovse ovse) {
        HsmSigner requests = new HsmSigner(hsmUrl, requestKey, "ES256");
        return new dev.difme.vc.ovse.Oid4vp(db, ovse, publicBase, platformDid, requests, requests::publicKey, () -> System.currentTimeMillis() / 1000);
    }

    @Produces @Singleton
    SurfaceEvents surface(EatAppraiser eat) { return new SurfaceEvents(eat, surfaceMaxAge); }

    @Produces @Singleton
    Mandates mandates(Db db, Schemas schemas, SurfaceEvents surface) {
        return new Mandates(db, schemas, surface, () -> System.currentTimeMillis() / 1000,
                new Mandates.Config(platformDid, publicBase, statusListId, statusListSize, 60));
    }

    // ---- CCA eSign bridge (Phase 1.6, ADR-034 §4) ----
    @ConfigProperty(name = "difme.esign.asp-id", defaultValue = "difme-asp") String aspId;
    @ConfigProperty(name = "difme.esign.asp-key", defaultValue = "esign-asp") String aspKey;
    @ConfigProperty(name = "difme.esign.mock-esp-key", defaultValue = "esign-mock-esp") String mockEspKey;
    @ConfigProperty(name = "difme.esign.max-wait-minutes", defaultValue = "30") int esignMaxWait;
    @ConfigProperty(name = "difme.esign.agent-workloads") String agentWorkloads;

    @Produces @Singleton
    Esign esign(Db db, Mandates mandates, SurfaceEvents surface) {
        HsmSigner asp = new HsmSigner(hsmUrl, aspKey, "ES256");
        HsmSigner espSigner = new HsmSigner(hsmUrl, mockEspKey, "ES256");
        java.util.function.LongSupplier clock = () -> System.currentTimeMillis() / 1000;
        MockEsp esp = new MockEsp(espSigner, espSigner::certificate, espSigner::publicKey, asp::publicKey, aspId, clock);
        return new Esign(db, mandates, surface, esp, asp, asp::certificate, clock,
                new Esign.Config(aspId, publicBase + "/v1/esign/response", publicBase, esignMaxWait, java.util.regex.Pattern.compile(agentWorkloads)));
    }

    // ---- OpenID4VCI issuer (Phase 1.7, ADR-034 §6) ----
    @ConfigProperty(name = "difme.issuer.status-list-id", defaultValue = "2") int credStatusListId;
    @ConfigProperty(name = "difme.issuer.sunbird-rc.enabled", defaultValue = "false") boolean sunbirdEnabled;
    @ConfigProperty(name = "difme.issuer.sunbird-rc.registry-url", defaultValue = "http://registry.sunbird-rc.svc:8081") String sunbirdUrl;
    @ConfigProperty(name = "difme.issuer.sunbird-rc.entity", defaultValue = "IssuedCredential") String sunbirdEntity;

    @Produces @Singleton
    dev.difme.vc.issuer.Oid4vci oid4vci(Db db, HsmSigner platform) {
        dev.difme.vc.issuer.IssuerPort port = new dev.difme.vc.issuer.BuiltinIssuer(platform, publicBase);
        // the registry sits inside the mesh with its own auth off; the waypoint admits only this service (no token to keep)
        if (sunbirdEnabled) port = new dev.difme.vc.issuer.SunbirdRcAdapter(port, sunbirdUrl, sunbirdEntity, () -> null);
        return new dev.difme.vc.issuer.Oid4vci(db, port, new dev.difme.vc.issuer.DigiLockerPort.Mock(), () -> System.currentTimeMillis() / 1000,
                new dev.difme.vc.issuer.Oid4vci.Config(publicBase, credStatusListId, statusListSize, 600, 300, 300, 60, 5));
    }
}
