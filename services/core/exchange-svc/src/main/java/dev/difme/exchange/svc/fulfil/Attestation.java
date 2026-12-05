package dev.difme.exchange.svc.fulfil;

import dev.difme.exchange.kernel.Canonical;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.Signature;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A signed statement by a party the exchange knows (registered Ed25519 key, name "role:id"), about one auction: what
 * kind of statement it is, when it was made and its claims. The signature covers the canonical JSON of everything but
 * the signature itself, the same rule as FR-01's invoice and delivery documents.
 */
public record Attestation(String type, String issuer, long auctionId, long issuedAtMs, Map<String, Object> claims, String signature) {
    public Map<String, Object> signed() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        m.put("issuer", issuer);
        m.put("auctionId", auctionId);
        m.put("issuedAtMs", issuedAtMs);
        m.put("claims", claims == null ? Map.of() : claims);
        return m;
    }

    public boolean verifies(PublicKey key) {
        if (key == null || signature == null) return false;
        try {
            Signature s = Signature.getInstance("Ed25519");
            s.initVerify(key);
            s.update(Canonical.json(signed()).getBytes(StandardCharsets.UTF_8));
            return s.verify(Base64.getDecoder().decode(signature));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return false;
        }
    }

    public String role() { return issuer == null || !issuer.contains(":") ? "" : issuer.substring(0, issuer.indexOf(':')); }

    public Object claim(String k) { return claims == null ? null : claims.get(k); }

    public String text(String k) { Object v = claim(k); return v == null ? null : v.toString(); }

    public long number(String k) {
        Object v = claim(k);
        if (v instanceof Number n) return n.longValue();
        try { return v == null ? Long.MIN_VALUE : Long.parseLong(v.toString()); } catch (NumberFormatException e) { return Long.MIN_VALUE; }
    }

    /** Signs a statement (simulated parties and tests). */
    public static Attestation sign(java.security.PrivateKey key, String type, String issuer, long auctionId, long issuedAtMs, Map<String, Object> claims) {
        Attestation a = new Attestation(type, issuer, auctionId, issuedAtMs, claims, null);
        try {
            Signature s = Signature.getInstance("Ed25519");
            s.initSign(key);
            s.update(Canonical.json(a.signed()).getBytes(StandardCharsets.UTF_8));
            return new Attestation(type, issuer, auctionId, issuedAtMs, claims, Base64.getEncoder().encodeToString(s.sign()));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
