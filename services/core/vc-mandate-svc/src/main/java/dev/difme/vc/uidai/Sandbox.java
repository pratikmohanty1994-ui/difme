package dev.difme.vc.uidai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import dev.difme.vc.jose.Signer;
import dev.difme.vc.mandate.Mandates;
import dev.difme.vc.mdoc.Mdoc;
import dev.difme.vc.sdjwt.SdJwt;
import dev.difme.vc.store.Db;
import java.security.PublicKey;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The UIDAI sandbox (ADR-034 §7): a deterministic stand-in issuer of Aadhaar credentials for CI and the cluster. It
 * follows what UIDAI publishes (claim names, ES256, typ {@code vc+sd-jwt}, {@code _sd_alg "SHA-256"}, holder binding in
 * {@code cnf}, a per-credential status URL with active, suspended and revoked; the mdoc namespace and docType) and marks
 * everything else simulated: its issuer is its own URL, never {@code https://uidai.gov.in}; issuance happens on request
 * here (UIDAI issues through its Aadhaar App); the status answer is an ES256 JWS of DIFME's design; validity is one year
 * (the mdoc page's default). Its signing key is an EC P-256 key generated inside the security module (label
 * {@code uidai-sandbox}); the sandbox never holds it.
 */
public final class Sandbox {
    public static final String STATUS_TYP = "uidai-status+jwt";
    static final long VALIDITY = 365L * 24 * 3600;

    public record Config(String issuer, String statusBase) {}

    /** A sandbox error; all of them are simulated (UIDAI publishes no error codes). */
    public static final class Problem extends RuntimeException {
        public final int status;
        public Problem(int status, String title) {
            super(title);
            this.status = status;
        }
    }

    private final Db db;
    private final Signer signer;
    private final Supplier<PublicKey> publicKey;
    private final Supplier<byte[]> certificate;
    private final LongSupplier now;
    private final Config cfg;

    public Sandbox(Db db, Signer signer, Supplier<PublicKey> publicKey, Supplier<byte[]> certificate, LongSupplier nowSeconds, Config cfg) {
        if (!AadhaarVc.ALG.equals(signer.alg())) throw new IllegalArgumentException("uidai sandbox: ES256 key");
        if (cfg.issuer().equals(AadhaarVc.UIDAI_ISS)) throw new IllegalArgumentException("uidai sandbox: not UIDAI's issuer");
        this.db = db;
        this.signer = signer;
        this.publicKey = publicKey;
        this.certificate = certificate;
        this.now = nowSeconds;
        this.cfg = cfg;
        db.tx(c -> {
            try (var s = c.createStatement()) {
                s.execute("""
                        CREATE TABLE IF NOT EXISTS uidai_sbx_credential (
                          id VARCHAR(36) PRIMARY KEY, resident VARCHAR(32) NOT NULL, format VARCHAR(16) NOT NULL,
                          status VARCHAR(12) NOT NULL, iat BIGINT NOT NULL, exp BIGINT NOT NULL)""");
            }
            return null;
        });
    }

    public String issuer() { return cfg.issuer(); }

    public PublicKey publicKey() { return publicKey.get(); }

    public String statusUrl(String id) { return cfg.statusBase() + "/credentials/status/" + id; }

    public record Issued(String credential_id, String format, String credential, boolean simulated) {}

    /** Issues an Aadhaar credential for a sandbox resident, bound to the holder's P-256 key. */
    public Issued issue(String resident, String format, JsonNode holderJwk) {
        Map<String, Object> r = Residents.ALL.get(resident);
        if (r == null) throw new Problem(404, "no sandbox resident " + resident);
        try {
            if (!(Jwk.toKey(holderJwk) instanceof java.security.interfaces.ECPublicKey)) throw new IllegalArgumentException();
        } catch (RuntimeException e) {
            throw new Problem(400, "holder_jwk: an EC P-256 public key (UIDAI lists EC P-256 only)");
        }
        long iat = now.getAsLong(), exp = iat + VALIDITY;
        String id = UUID.randomUUID().toString(); // UUID v4, as UIDAI's id example
        Map<String, Object> claims = new LinkedHashMap<>(r);
        claims.put("CredentialIssuingDate", LocalDate.ofInstant(Instant.ofEpochSecond(iat), ZoneOffset.UTC).toString());
        String credential = switch (format) {
            case "dc+sd-jwt" -> sdJwt(id, iat, exp, claims, holderJwk);
            case "mso_mdoc" -> {
                Map<String, Object> el = new LinkedHashMap<>();
                claims.forEach((k, v) -> el.put(AadhaarVc.mdocName(k), v));
                yield B64.enc(Mdoc.issue(AadhaarVc.MDOC_DOCTYPE, AadhaarVc.MDOC_NAMESPACE, el, Jwk.toKey(holderJwk),
                        Instant.ofEpochSecond(iat), Instant.ofEpochSecond(exp), signer, certificate.get()));
            }
            default -> throw new Problem(400, "format: dc+sd-jwt or mso_mdoc");
        };
        db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("INSERT INTO uidai_sbx_credential (id, resident, format, status, iat, exp) VALUES (?,?,?,?,?,?)")) {
                p.setString(1, id);
                p.setString(2, resident);
                p.setString(3, format);
                p.setString(4, "active");
                p.setLong(5, iat);
                p.setLong(6, exp);
                p.executeUpdate();
            }
            return null;
        });
        return new Issued(id, format, credential, true);
    }

    private String sdJwt(String id, long iat, long exp, Map<String, Object> claims, JsonNode holderJwk) {
        ObjectNode c = Jwk.JSON.createObjectNode();
        c.put("iss", cfg.issuer());
        c.put("id", id);
        c.put("iat", iat);
        c.put("exp", exp);
        c.put("status", statusUrl(id));
        claims.forEach((k, v) -> c.set(k, Jwk.JSON.valueToTree(v)));
        ObjectNode h = Jwk.JSON.createObjectNode().put("typ", AadhaarVc.TYP);
        return SdJwt.issue(c, claims.keySet(), holderJwk, h, AadhaarVc.SD_ALG, signer);
    }

    /** The status of one credential: an ES256 JWS {@code {iss, id, status, iat}} (format simulated: UIDAI says only "signed"). */
    public String status(String id) {
        String st = db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT status FROM uidai_sbx_credential WHERE id = ?")) {
                p.setString(1, id);
                try (ResultSet r = p.executeQuery()) {
                    return r.next() ? r.getString(1) : null;
                }
            }
        });
        if (st == null) throw new Problem(404, "no credential " + id);
        ObjectNode b = Jwk.JSON.createObjectNode().put("iss", cfg.issuer()).put("id", id).put("status", st).put("iat", now.getAsLong());
        return Jws.sign(Jwk.JSON.createObjectNode().put("typ", STATUS_TYP), b, signer);
    }

    /** Sets a credential's status (the sandbox's operator; UIDAI changes status on its side). */
    public void setStatus(String id, String status) {
        if (!AadhaarVc.STATUS.contains(status)) throw new Problem(400, "status: active, suspended or revoked");
        int n = db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("UPDATE uidai_sbx_credential SET status = ? WHERE id = ? AND status <> 'revoked'")) {
                p.setString(1, status);
                p.setString(2, id);
                return p.executeUpdate();
            }
        });
        if (n == 0) throw new Problem(409, "no such credential, or already revoked");
    }

    /** The issuer's JWKS (UIDAI references a JWKS by kid but publishes no URL; the sandbox serves its own). */
    public String jwks() {
        ObjectNode k = Jwk.fromKey(publicKey()).put("kid", signer.kid()).put("alg", AadhaarVc.ALG).put("use", "sig");
        return Mandates.json(Map.of("keys", List.of(k)));
    }
}
