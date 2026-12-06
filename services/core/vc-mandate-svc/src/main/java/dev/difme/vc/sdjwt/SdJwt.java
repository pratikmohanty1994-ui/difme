package dev.difme.vc.sdjwt;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import dev.difme.vc.jose.Signer;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * SD-JWT (RFC 9901) for SD-JWT VCs, with key binding. Selective disclosure is for top-level claims only (object
 * properties of the payload); array-element and nested disclosures are refused on verification, since DIFME never
 * issues them. Digest algorithm sha-256 only. The issuer's signature comes from a {@link Signer} (the security module),
 * the holder's key-binding JWT from the holder's own device; this class holds no private key.
 */
public final class SdJwt {
    private SdJwt() {}

    static final ObjectMapper JSON = new ObjectMapper();
    private static final SecureRandom RNG = new SecureRandom();
    /** Claims that are never selectively disclosable: they make the token verifiable at all (RFC 9901 §9.7, SD-JWT VC). */
    static final Set<String> ALWAYS_PLAIN = Set.of("iss", "iat", "nbf", "exp", "cnf", "vct", "status", "_sd", "_sd_alg", "...");

    /** One disclosure: [salt, name, value] and its base64url form as it travels. */
    public record Disclosure(String salt, String name, JsonNode value, String encoded) {
        public String digest() { return B64.sha256b64(encoded); }

        static Disclosure create(String name, JsonNode value) {
            byte[] s = new byte[16];
            RNG.nextBytes(s);
            ArrayNode a = JSON.createArrayNode().add(B64.enc(s)).add(name).add(value);
            return new Disclosure(B64.enc(s), name, value, B64.enc(a.toString()));
        }

        public static Disclosure parse(String encoded) {
            JsonNode a;
            try {
                a = JSON.readTree(B64.dec(encoded));
            } catch (java.io.IOException | IllegalArgumentException e) {
                throw new IllegalArgumentException("sd-jwt: unreadable disclosure");
            }
            if (!a.isArray()) throw new IllegalArgumentException("sd-jwt: disclosure is not an array");
            if (a.size() == 2) throw new IllegalArgumentException("sd-jwt: array-element disclosures are not accepted");
            if (a.size() != 3 || !a.get(0).isTextual() || !a.get(1).isTextual()) throw new IllegalArgumentException("sd-jwt: disclosure shape");
            String name = a.get(1).asText();
            if (name.equals("_sd") || name.equals("...")) throw new IllegalArgumentException("sd-jwt: disclosure name " + name + " refused");
            return new Disclosure(a.get(0).asText(), name, a.get(2), encoded);
        }
    }

    /** An SD-JWT split into its parts: the issuer JWT, the disclosures, and the key-binding JWT (null if none). */
    public record Parts(String jwt, List<String> disclosures, String kbJwt) {
        /** The serialization the KB-JWT's sd_hash covers: issuer JWT and disclosures, each followed by '~'. */
        public String withoutKb() {
            StringBuilder b = new StringBuilder(jwt).append('~');
            for (String d : disclosures) b.append(d).append('~');
            return b.toString();
        }

        public static Parts of(String s) {
            if (s == null || !s.contains("~")) throw new IllegalArgumentException("sd-jwt: no '~' separator");
            String[] p = s.split("~", -1);
            List<String> ds = new ArrayList<>();
            for (int i = 1; i < p.length - 1; i++) {
                if (p[i].isEmpty()) throw new IllegalArgumentException("sd-jwt: empty disclosure");
                ds.add(p[i]);
            }
            String last = p[p.length - 1];
            return new Parts(p[0], ds, last.isEmpty() ? null : last);
        }
    }

    /**
     * Issues an SD-JWT: every claim named in {@code selective} becomes a disclosure (its digest in {@code _sd}), the
     * rest stay plain. {@code holderJwk} goes in {@code cnf.jwk} so a presentation needs the holder's key binding.
     * Returns {@code <jwt>~<d1>~...~<dn>~}.
     */
    public static String issue(ObjectNode claims, Collection<String> selective, JsonNode holderJwk, String typ, Signer issuer) {
        return issue(claims, selective, holderJwk, JSON.createObjectNode().put("typ", typ), "sha-256", issuer);
    }

    /**
     * As {@link #issue(ObjectNode, Collection, JsonNode, String, Signer)} with the protected header and the {@code _sd_alg}
     * spelling given: UIDAI's Aadhaar SD-JWT writes {@code "SHA-256"} (the IANA name is {@code sha-256}; both mean
     * SHA-256 and both are accepted by {@link #verify}).
     */
    public static String issue(ObjectNode claims, Collection<String> selective, JsonNode holderJwk, ObjectNode header, String sdAlg, Signer issuer) {
        if (!sdAlg.equalsIgnoreCase("sha-256")) throw new IllegalArgumentException("sd-jwt: only SHA-256");
        ObjectNode payload = JSON.createObjectNode();
        List<Disclosure> ds = new ArrayList<>();
        TreeSet<String> digests = new TreeSet<>(); // sorted, so the order says nothing about the claims (RFC 9901 §4.2.4.1)
        for (var e : claims.properties()) {
            if (selective.contains(e.getKey())) {
                if (ALWAYS_PLAIN.contains(e.getKey())) throw new IllegalArgumentException("sd-jwt: " + e.getKey() + " cannot be selectively disclosed");
                Disclosure d = Disclosure.create(e.getKey(), e.getValue());
                ds.add(d);
                digests.add(d.digest());
            } else {
                if (e.getKey().equals("_sd") || e.getKey().equals("_sd_alg")) throw new IllegalArgumentException("sd-jwt: reserved claim " + e.getKey());
                payload.set(e.getKey(), e.getValue());
            }
        }
        for (String s : selective) if (!claims.has(s)) throw new IllegalArgumentException("sd-jwt: no claim " + s);
        if (!digests.isEmpty()) {
            ArrayNode sd = payload.putArray("_sd");
            digests.forEach(sd::add);
        }
        payload.put("_sd_alg", sdAlg);
        if (holderJwk != null) {
            Jwk.toKey(holderJwk); // a usable public key, no private members
            payload.putObject("cnf").set("jwk", holderJwk);
        }
        StringBuilder b = new StringBuilder(Jws.sign(header.deepCopy(), payload, issuer)).append('~');
        for (Disclosure d : ds) b.append(d.encoded()).append('~');
        return b.toString();
    }

    /**
     * The holder's presentation: keeps the disclosures whose claim name is in {@code reveal} and, when the token is
     * key-bound, appends a KB-JWT signed with the holder's key over aud, nonce, iat and sd_hash.
     */
    public static String present(String sdJwt, Set<String> reveal, Signer holder, String aud, String nonce, long iat) {
        Parts p = Parts.of(sdJwt);
        if (p.kbJwt() != null) throw new IllegalArgumentException("sd-jwt: already a presentation");
        List<String> keep = new ArrayList<>();
        for (String d : p.disclosures()) if (reveal.contains(Disclosure.parse(d).name())) keep.add(d);
        Parts out = new Parts(p.jwt(), keep, null);
        String base = out.withoutKb();
        if (holder == null) return base;
        ObjectNode kb = JSON.createObjectNode().put("iat", iat).put("aud", aud).put("nonce", nonce).put("sd_hash", B64.sha256b64(base));
        return base + Jws.sign(JSON.createObjectNode().put("typ", "kb+jwt"), kb, holder);
    }

    /** What a verifier learns: the issuer's plain claims with the disclosed ones merged in, and the holder key. */
    public record Verified(ObjectNode header, ObjectNode claims, JsonNode holderJwk, List<String> disclosed) {}

    /** Verifier policy for one presentation. {@code requireKb}: a key-bound token presented without KB-JWT is refused. */
    public record Expect(String typ, String aud, String nonce, long now, long skewSeconds, long kbMaxAgeSeconds) {}

    /**
     * Verifies a presentation (RFC 9901 §7): issuer signature and typ, sha-256 digests, every disclosure's digest present
     * exactly once and no disclosure repeated, no disclosed claim overriding a plain one, exp/nbf, and — when the token
     * carries cnf — a KB-JWT signed by that key with the expected aud and nonce, a fresh iat and a matching sd_hash.
     */
    public static Verified verify(String presentation, PublicKey issuerKey, Expect x) {
        Parts p = Parts.of(presentation);
        Jws.Parsed j = Jws.verify(p.jwt(), issuerKey);
        if (x.typ() != null && !x.typ().equals(j.header().path("typ").asText())) throw new IllegalArgumentException("sd-jwt: typ " + j.header().path("typ").asText());
        ObjectNode payload = j.payload();
        String alg = payload.path("_sd_alg").asText("sha-256");
        if (!alg.equalsIgnoreCase("sha-256")) throw new IllegalArgumentException("sd-jwt: _sd_alg " + alg + " refused");
        Set<String> digests = new HashSet<>();
        for (JsonNode d : payload.path("_sd")) if (!digests.add(d.asText())) throw new IllegalArgumentException("sd-jwt: repeated digest");
        ObjectNode claims = payload.deepCopy();
        claims.remove("_sd");
        claims.remove("_sd_alg");
        Set<String> seen = new HashSet<>();
        List<String> names = new ArrayList<>();
        for (String enc : p.disclosures()) {
            if (!seen.add(enc)) throw new IllegalArgumentException("sd-jwt: disclosure repeated");
            Disclosure d = Disclosure.parse(enc);
            if (!digests.contains(d.digest())) throw new IllegalArgumentException("sd-jwt: disclosure not issued");
            if (claims.has(d.name())) throw new IllegalArgumentException("sd-jwt: disclosure overrides claim " + d.name());
            claims.set(d.name(), d.value());
            names.add(d.name());
        }
        long skew = x.skewSeconds();
        if (payload.has("exp") && x.now() > payload.path("exp").asLong() + skew) throw new IllegalArgumentException("sd-jwt: expired");
        if (payload.has("nbf") && x.now() + skew < payload.path("nbf").asLong()) throw new IllegalArgumentException("sd-jwt: not yet valid");
        JsonNode holderJwk = payload.path("cnf").path("jwk");
        if (holderJwk.isMissingNode()) {
            if (p.kbJwt() != null) throw new IllegalArgumentException("sd-jwt: key binding without cnf");
            return new Verified(j.header(), claims, null, names);
        }
        if (p.kbJwt() == null) throw new IllegalArgumentException("sd-jwt: key binding required");
        Jws.Parsed kb = Jws.verify(p.kbJwt(), Jwk.toKey(holderJwk));
        if (!"kb+jwt".equals(kb.header().path("typ").asText())) throw new IllegalArgumentException("sd-jwt: KB-JWT typ");
        ObjectNode k = kb.payload();
        if (x.aud() == null || !x.aud().equals(k.path("aud").asText())) throw new IllegalArgumentException("sd-jwt: KB-JWT aud");
        if (x.nonce() == null || !x.nonce().equals(k.path("nonce").asText())) throw new IllegalArgumentException("sd-jwt: KB-JWT nonce");
        long iat = k.path("iat").asLong(-1);
        if (iat < 0 || iat > x.now() + skew || iat < x.now() - x.kbMaxAgeSeconds()) throw new IllegalArgumentException("sd-jwt: KB-JWT iat");
        if (!B64.sha256b64(p.withoutKb()).equals(k.path("sd_hash").asText())) throw new IllegalArgumentException("sd-jwt: KB-JWT sd_hash");
        return new Verified(j.header(), claims, holderJwk, names);
    }
}
