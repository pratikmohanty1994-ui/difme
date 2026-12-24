package dev.difme.vc.ovse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.AadhaarGuard;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import dev.difme.vc.jose.Signer;
import dev.difme.vc.mandate.Mandates;
import dev.difme.vc.mdoc.Mdoc;
import dev.difme.vc.sdjwt.SdJwt;
import dev.difme.vc.store.Db;
import dev.difme.vc.uidai.AadhaarVc;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.LongSupplier;

/**
 * DIFME as an Offline Verification Seeking Entity (ADR-034 §§7-9). A holder presents an Aadhaar credential (SD-JWT with
 * a key-binding JWT, or an mdoc DeviceResponse) for one purpose; the OVSE checks the issuer's signature, the holder's
 * binding to this verifier and nonce, and the live status, then keeps only the claims the purpose allows. The holder
 * must disclose no more than that (data minimisation: an over-disclosure is refused, not trimmed). The kept claims are
 * sealed by the security module under the consent; the holder gets a signed consent receipt, and withdrawing consent
 * deletes them and returns a signed deletion receipt. The subject is a salted digest (HMAC in the security module over
 * the holder key's thumbprint), stable for this OVSE only. No value that could be an Aadhaar number is accepted.
 */
public final class Ovse {
    public static final String RECEIPT_TYP = "consent-receipt+jwt";
    public static final String DELETION_TYP = "deletion-receipt+jwt";

    /** A purpose and the claims it may use: required ones must be disclosed, optional ones may be. */
    public record Purpose(Set<String> required, Set<String> optional, long retainSeconds) {
        boolean allows(String claim) { return required.contains(claim) || optional.contains(claim); }
    }

    /** The purposes in api/openapi/vc-mandate.openapi.yaml (OvsePresentation.purpose). */
    public static final Map<String, Purpose> PURPOSES = Map.of(
            "age_check", new Purpose(Set.of("AgeAbove18"), Set.of(), 0),
            // a buying partner on OfferMate: an adult with a UIDAI-backed credential, the subject digest naming one person
            "partner_kyc", new Purpose(Set.of("AgeAbove18", "MaskedUID"), Set.of(), 0),
            "account_opening", new Purpose(Set.of("ResidentName", "Dob", "Gender", "Address", "MaskedUID"),
                    Set.of("ResidentImage", "Pincode", "AgeAbove18", "MaskedMobile", "CareOf"), 30L * 24 * 3600),
            "mf_kyc", new Purpose(Set.of("ResidentName", "Dob", "Address", "MaskedUID"),
                    Set.of("Gender", "Pincode", "ResidentImage", "AgeAbove18"), 30L * 24 * 3600));

    /** Keyed operations in the security module. */
    public interface Keys {
        byte[] subjectMac(byte[] data);
        byte[] seal(byte[] plaintext, byte[] aad);
    }

    public record Config(String verifierId, long skewSeconds, long kbMaxAgeSeconds) {}

    public record Result(boolean verified, ObjectNode claims, String subject_digest, String consent_receipt_id, String consent_receipt, boolean simulated) {}

    public record Deletion(String receipt_id, String deleted_at, String jws) {}

    private final Db db;
    private final IssuerTrust trust;
    private final Keys keys;
    private final Signer platform;
    private final LongSupplier now;
    private final Config cfg;

    public Ovse(Db db, IssuerTrust trust, Keys keys, Signer platform, LongSupplier nowSeconds, Config cfg) {
        this.db = db;
        this.trust = trust;
        this.keys = keys;
        this.platform = platform;
        this.now = nowSeconds;
        this.cfg = cfg;
        db.tx(c -> {
            try (var s = c.createStatement()) {
                s.execute("""
                        CREATE TABLE IF NOT EXISTS vc_ovse_consent (
                          id VARCHAR(36) PRIMARY KEY, purpose VARCHAR(32) NOT NULL, subject_digest VARCHAR(64) NOT NULL,
                          claim_names TEXT NOT NULL, sealed TEXT NOT NULL, issuer VARCHAR(300) NOT NULL, created_at BIGINT NOT NULL,
                          retain_until BIGINT NOT NULL)""");
                s.execute("CREATE TABLE IF NOT EXISTS vc_ovse_nonce (nonce VARCHAR(128) PRIMARY KEY, at BIGINT NOT NULL)");
                // the signed deletion receipts, kept so the data principal can fetch one for a consent that lapsed
                s.execute("""
                        CREATE TABLE IF NOT EXISTS vc_ovse_deletion (
                          receipt_id VARCHAR(36) PRIMARY KEY, reason VARCHAR(16) NOT NULL, deleted_at BIGINT NOT NULL, jws TEXT NOT NULL)""");
                s.execute("CREATE INDEX IF NOT EXISTS vc_ovse_consent_retain ON vc_ovse_consent (retain_until)");
            }
            return null;
        });
    }

    /** Verifies one presentation; problems are {@link Mandates.Problem}s with the HTTP status to answer. */
    public Result verify(String format, String presentation, String purposeName, String nonce) {
        return verify(format, presentation, purposeName, nonce, cfg.verifierId());
    }

    /**
     * As {@link #verify(String, String, String, String)}, with the audience the holder's binding must name: the
     * verifier's own identifier for direct calls, an OpenID4VP request's Client Identifier (prefix included) there.
     */
    public Result verify(String format, String presentation, String purposeName, String nonce, String aud) {
        Purpose purpose = PURPOSES.get(purposeName);
        if (purpose == null) throw new Mandates.Problem(400, "purpose: " + String.join(", ", new TreeSet<>(PURPOSES.keySet())));
        if (nonce == null || nonce.length() < 16 || nonce.length() > 128) throw new Mandates.Problem(400, "nonce: 16 to 128 characters");
        if (presentation == null || presentation.isBlank()) throw new Mandates.Problem(400, "presentation is required");
        long t = now.getAsLong();
        ObjectNode claims;
        JsonNode holderJwk;
        String iss;
        try {
            switch (format == null ? "" : format) {
                case "dc+sd-jwt" -> {
                    Jws.Parsed j = Jws.parse(SdJwt.Parts.of(presentation).jwt());
                    iss = j.payload().path("iss").asText();
                    PublicKey k = trust.key(iss, j.header().path("kid").asText(null));
                    if (k == null) throw new Mandates.Problem(422, "issuer not trusted");
                    SdJwt.Verified v = SdJwt.verify(presentation, k,
                            new SdJwt.Expect(AadhaarVc.TYP, aud, nonce, t, cfg.skewSeconds(), cfg.kbMaxAgeSeconds()));
                    if (v.holderJwk() == null) throw new Mandates.Problem(422, "the credential is not bound to a holder key");
                    String status = trust.status(iss, v.claims().path("status").asText(null));
                    if (!"active".equals(status)) throw new Mandates.Problem(422, "credential " + status);
                    claims = Jwk.JSON.createObjectNode();
                    for (String n : v.disclosed()) claims.set(n, v.claims().get(n));
                    holderJwk = v.holderJwk();
                }
                case "mso_mdoc" -> {
                    Mdoc.Verified v = Mdoc.verify(presentation, AadhaarVc.MDOC_DOCTYPE, trust.mdocKeys(), aud, nonce, Instant.ofEpochSecond(t));
                    iss = "mdoc:" + AadhaarVc.MDOC_DOCTYPE; // validity window only: UIDAI publishes no status for mdoc
                    claims = Jwk.JSON.createObjectNode();
                    v.claims().properties().forEach(e -> claims.set(AadhaarVc.claimName(e.getKey()), e.getValue()));
                    holderJwk = v.deviceJwk();
                }
                default -> throw new Mandates.Problem(400, "format: dc+sd-jwt or mso_mdoc");
            }
        } catch (IllegalArgumentException e) {
            throw new Mandates.Problem(422, String.valueOf(e.getMessage()));
        }
        List<String> over = new ArrayList<>();
        for (var it = claims.fieldNames(); it.hasNext(); ) {
            String n = it.next();
            if (!purpose.allows(n)) over.add(n);
        }
        if (!over.isEmpty()) throw new Mandates.Problem(422, "over_disclosure: " + purposeName + " does not use " + new TreeSet<>(over));
        List<String> missing = new ArrayList<>();
        for (String r : purpose.required()) if (!claims.has(r)) missing.add(r);
        if (!missing.isEmpty()) throw new Mandates.Problem(422, "missing claims for " + purposeName + ": " + new TreeSet<>(missing));
        if (AadhaarGuard.matches(claims)) throw new Mandates.Problem(422, "a disclosed value looks like an Aadhaar number: refused");
        boolean simulated = !iss.startsWith("mdoc:") ? trust.simulated(iss) : true;
        String subject = B64.enc(keys.subjectMac((cfg.verifierId() + "|" + Jwk.thumbprint(holderJwk)).getBytes(StandardCharsets.UTF_8)));
        String id = Mandates.uuid7();
        long retainUntil = t + purpose.retainSeconds();
        TreeSet<String> names = new TreeSet<>();
        claims.fieldNames().forEachRemaining(names::add);
        String sealed = purpose.retainSeconds() == 0 ? "" : B64.enc(keys.seal(claims.toString().getBytes(StandardCharsets.UTF_8), id.getBytes(StandardCharsets.US_ASCII)));
        String issuer = iss;
        db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("INSERT INTO vc_ovse_nonce (nonce, at) VALUES (?, ?)")) {
                p.setString(1, nonce);
                p.setLong(2, t);
                p.executeUpdate();
            } catch (SQLException e) {
                if (Db.duplicate(e)) throw new Mandates.Problem(422, "nonce already used");
                throw e;
            }
            try (PreparedStatement p = c.prepareStatement("INSERT INTO vc_ovse_consent (id, purpose, subject_digest, claim_names, sealed, issuer, created_at, retain_until) VALUES (?,?,?,?,?,?,?,?)")) {
                p.setString(1, id);
                p.setString(2, purposeName);
                p.setString(3, subject);
                p.setString(4, String.join(",", names));
                p.setString(5, sealed);
                p.setString(6, issuer);
                p.setLong(7, t);
                p.setLong(8, retainUntil);
                p.executeUpdate();
            }
            return null;
        });
        ObjectNode r = Jwk.JSON.createObjectNode();
        r.put("jti", id).put("iat", t).put("iss", cfg.verifierId()).put("purpose", purposeName).put("subject_digest", subject);
        names.forEach(r.putArray("claims")::add);
        r.put("credential_issuer", issuer).put("retain_until", retainUntil).put("simulated", simulated);
        String receipt = Jws.sign(Jwk.JSON.createObjectNode().put("typ", RECEIPT_TYP), r, platform);
        return new Result(true, claims, subject, id, receipt, simulated);
    }

    /** Withdraws consent: the sealed claims are deleted and a signed deletion receipt returned. */
    public Deletion withdraw(String receiptId) {
        long t = now.getAsLong();
        Deletion d = db.tx(c -> delete(c, receiptId, "withdrawn", t, Long.MAX_VALUE));
        if (d == null) throw new Mandates.Problem(404, "no consent " + receiptId);
        return d;
    }

    /**
     * Deletes up to {@code limit} consents whose retention ended (DPDP Act 2023 s. 8(7): erase once the purpose is served),
     * each with a signed deletion receipt kept for the data principal. Each row is deleted in its own transaction and only
     * if it is still there and still past its date, so replicas purging at once each delete a row at most once.
     */
    public int purgeExpired(int limit) {
        long t = now.getAsLong();
        List<String> due = db.tx(c -> {
            List<String> ids = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement("SELECT id FROM vc_ovse_consent WHERE retain_until <= ? ORDER BY retain_until LIMIT ?")) {
                p.setLong(1, t);
                p.setInt(2, limit);
                try (ResultSet rs = p.executeQuery()) {
                    while (rs.next()) ids.add(rs.getString(1));
                }
            }
            return ids;
        });
        int n = 0;
        for (String id : due) if (db.tx(c -> delete(c, id, "retention", t, t)) != null) n++;
        return n;
    }

    /** The deletion receipt of a consent that was withdrawn or purged. */
    public Deletion deletion(String receiptId) {
        return db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT deleted_at, jws FROM vc_ovse_deletion WHERE receipt_id = ?")) {
                p.setString(1, receiptId);
                try (ResultSet rs = p.executeQuery()) {
                    if (!rs.next()) throw new Mandates.Problem(404, "no deletion for " + receiptId);
                    return new Deletion(receiptId, Instant.ofEpochSecond(rs.getLong(1)).toString(), rs.getString(2));
                }
            }
        });
    }

    /** Deletes one consent if it exists and its retention ends by {@code dueBy}; null when there was nothing to delete. */
    private Deletion delete(java.sql.Connection c, String receiptId, String reason, long t, long dueBy) throws SQLException {
        String[] row;
        try (PreparedStatement p = c.prepareStatement("SELECT claim_names, sealed, subject_digest, purpose FROM vc_ovse_consent WHERE id = ? AND retain_until <= ? FOR UPDATE")) {
            p.setString(1, receiptId);
            p.setLong(2, dueBy);
            try (ResultSet rs = p.executeQuery()) {
                if (!rs.next()) return null;
                row = new String[] {rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)};
            }
        }
        try (PreparedStatement p = c.prepareStatement("DELETE FROM vc_ovse_consent WHERE id = ?")) {
            p.setString(1, receiptId);
            if (p.executeUpdate() != 1) return null;
        }
        String deletedAt = Instant.ofEpochSecond(t).toString();
        ObjectNode d = Jwk.JSON.createObjectNode();
        d.put("jti", Mandates.uuid7()).put("iat", t).put("iss", cfg.verifierId()).put("receipt_id", receiptId).put("deleted_at", deletedAt)
                .put("reason", reason).put("purpose", row[3]).put("subject_digest", row[2]).put("sealed_digest", B64.sha256b64(row[1]));
        var names = d.putArray("claims");
        for (String n : row[0].split(",")) if (!n.isEmpty()) names.add(n);
        String jws = Jws.sign(Jwk.JSON.createObjectNode().put("typ", DELETION_TYP), d, platform);
        try (PreparedStatement p = c.prepareStatement("INSERT INTO vc_ovse_deletion (receipt_id, reason, deleted_at, jws) VALUES (?,?,?,?)")) {
            p.setString(1, receiptId);
            p.setString(2, reason);
            p.setLong(3, t);
            p.setString(4, jws);
            p.executeUpdate();
        }
        return new Deletion(receiptId, deletedAt, jws);
    }
}
