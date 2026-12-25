package dev.difme.vc.ovse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import dev.difme.vc.jose.Signer;
import dev.difme.vc.mandate.Mandates;
import dev.difme.vc.store.Db;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * OpenID for Verifiable Presentations 1.0 (final, 9 July 2025) in front of the OVSE checks: a relying party inside DIFME
 * (account opening, MF KYC) asks for a presentation for one {@link Ovse#PURPOSES purpose}; the holder's wallet answers
 * at the response URI; the relying party collects the verified claims.
 *
 * <p>As the specification has it (sections cited): Client Identifier Prefix {@code decentralized_identifier} (5.9.3)
 * with the platform's own {@code did:web}, so every request is signed: the link carries only {@code client_id} and
 * {@code request_uri}, and the wallet fetches a JWT with {@code typ} {@code oauth-authz-req+jwt} (section 5, RFC 9101) whose
 * {@code kid} names a key in the platform's DID document ({@code /.well-known/did.json}). That key is made in the
 * security module and never leaves it. Inside the request: {@code aud} {@code https://self-issued.me/v2} (5.8);
 * {@code response_type=vp_token} and {@code response_mode=direct_post} with {@code response_uri} (8.2); a fresh
 * {@code nonce} and a {@code state} (5.2, 5.3); a DCQL query (6) for one {@code dc+sd-jwt} credential with {@code claims} by {@code path} and {@code claim_sets}
 * (the purpose's required and optional claims first, the required ones alone second). The response is form-encoded
 * {@code vp_token} (a JSON object keyed by the credential query id, one presentation in its array, 8.1) and
 * {@code state}; the verifier answers 200 {@code application/json}, with {@code redirect_uri} carrying a fresh
 * {@code response_code} when the relying party gave one (same-device flow, 14.2), and the Key Binding JWT's {@code aud}
 * must be the Client Identifier with its prefix and its {@code nonce} the request's (B.3.6, 14.1.2).
 *
 * <p>DIFME's choices, not from the specification: UIDAI's published Aadhaar SD-JWT carries no {@code vct}, so the DCQL
 * query names it by the docType UIDAI publishes for mdoc ({@code in.gov.uidai.aadhaar.1}) and the DIFME wallet maps a
 * {@code vc+sd-jwt} credential from a trusted Aadhaar issuer to it; requests live 300 s and answer once.
 */
public final class Oid4vp {
    public static final String QUERY_ID = "aadhaar";
    public static final String AADHAAR_VCT = "in.gov.uidai.aadhaar.1";
    public static final long TTL_SECONDS = 300;
    /** {@code typ} of a signed request (OpenID4VP 5) and the media type it is served with (RFC 9101 10.2). */
    public static final String REQUEST_TYP = "oauth-authz-req+jwt", REQUEST_MEDIA_TYPE = "application/" + REQUEST_TYP;
    /** {@code aud} of a request to a wallet found by its link and not by its metadata (OpenID4VP 5.8). */
    static final String WALLET_AUD = "https://self-issued.me/v2";

    public record Created(String request_id, String client_id, String authorization_request, long expires_at) {}

    private final Db db;
    private final Ovse ovse;
    private final String publicBase, did;
    private final Signer signer;
    private final Supplier<PublicKey> publicKey;
    private final LongSupplier now;
    private final SecureRandom random = new SecureRandom();

    /** {@code did} is the did:web of {@code publicBase}'s host; {@code signer} signs requests, {@code publicKey} is its public half. */
    public Oid4vp(Db db, Ovse ovse, String publicBase, String did, Signer signer, Supplier<PublicKey> publicKey, LongSupplier nowSeconds) {
        this.db = db;
        this.ovse = ovse;
        this.publicBase = publicBase.endsWith("/") ? publicBase.substring(0, publicBase.length() - 1) : publicBase;
        // a wallet resolves the DID at its own host: with any other host it would refuse every request
        if (!did.equals("did:web:" + URI.create(this.publicBase + "/").getRawAuthority().replace(":", "%3A")))
            throw new IllegalArgumentException("the platform DID " + did + " is not the did:web of " + publicBase);
        this.did = did;
        this.signer = signer;
        this.publicKey = publicKey;
        this.now = nowSeconds;
        db.tx(c -> {
            try (var s = c.createStatement()) {
                s.execute("""
                        CREATE TABLE IF NOT EXISTS vc_oid4vp (
                          id VARCHAR(36) PRIMARY KEY, purpose VARCHAR(32) NOT NULL, nonce VARCHAR(64) NOT NULL, state VARCHAR(64) NOT NULL,
                          redirect_uri VARCHAR(500), created_at BIGINT NOT NULL, status VARCHAR(16) NOT NULL,
                          response_code_hash VARCHAR(64), result TEXT, error VARCHAR(300))""");
                s.execute("ALTER TABLE vc_oid4vp ADD COLUMN IF NOT EXISTS request TEXT");   // the signed request the wallet fetches
            }
            return null;
        });
    }

    String responseUri(String id) { return publicBase + "/oid4vp/response/" + id; }

    String requestUri(String id) { return publicBase + "/oid4vp/request/" + id; }

    /** The Client Identifier with its prefix; also the {@code aud} of the holder's Key Binding JWT (14.1.2). */
    String clientId() { return "decentralized_identifier:" + did; }

    private String keyId() { return did + "#" + signer.kid(); }

    /** The platform's DID document (did:web): the public key its presentation requests are signed with. */
    public ObjectNode didDocument() {
        ObjectNode d = Jwk.JSON.createObjectNode();
        d.putArray("@context").add("https://www.w3.org/ns/did/v1").add("https://w3id.org/security/suites/jws-2020/v1");
        d.put("id", did);
        ObjectNode m = d.putArray("verificationMethod").addObject().put("id", keyId()).put("type", "JsonWebKey2020").put("controller", did);
        m.set("publicKeyJwk", Jwk.fromKey(publicKey.get()).put("alg", signer.alg()).put("use", "sig"));
        d.putArray("authentication").add(keyId());
        return d;
    }

    private String token() {
        byte[] b = new byte[32];
        random.nextBytes(b);
        return B64.enc(b);
    }

    /** The DCQL query for a purpose (OpenID4VP 1.0 section 6). */
    static ObjectNode dcql(Ovse.Purpose p) {
        ObjectNode q = Jwk.JSON.createObjectNode();
        ObjectNode cred = q.putArray("credentials").addObject();
        cred.put("id", QUERY_ID).put("format", "dc+sd-jwt");
        cred.putObject("meta").putArray("vct_values").add(AADHAAR_VCT);
        ArrayNode claims = cred.putArray("claims");
        TreeSet<String> req = new TreeSet<>(p.required()), opt = new TreeSet<>(p.optional());
        for (String n : req) claims.addObject().put("id", n).putArray("path").add(n);
        for (String n : opt) claims.addObject().put("id", n).putArray("path").add(n);
        ArrayNode sets = cred.putArray("claim_sets");
        if (!opt.isEmpty()) {
            ArrayNode all = sets.addArray();
            req.forEach(all::add);
            opt.forEach(all::add);
        }
        ArrayNode only = sets.addArray();
        req.forEach(only::add);
        return q;
    }

    /** A new request for a purpose; {@code redirectUri} (optional) is where the wallet sends the user afterwards. */
    public Created create(String purposeName, String redirectUri) {
        Ovse.Purpose p = Ovse.PURPOSES.get(purposeName);
        if (p == null) throw new Mandates.Problem(400, "purpose: " + String.join(", ", new TreeSet<>(Ovse.PURPOSES.keySet())));
        if (redirectUri != null && !redirectUri.isEmpty()
                && (!redirectUri.startsWith("https://") || redirectUri.length() > 400 || redirectUri.contains("#")))
            throw new Mandates.Problem(400, "redirect_uri: an https URI without a fragment, at most 400 characters");
        String id = Mandates.uuid7(), nonce = token(), state = token();
        long t = now.getAsLong();
        ObjectNode claims = Jwk.JSON.createObjectNode().put("client_id", clientId()).put("aud", WALLET_AUD).put("iat", t).put("exp", t + TTL_SECONDS)
                .put("response_type", "vp_token").put("response_mode", "direct_post").put("response_uri", responseUri(id))
                .put("nonce", nonce).put("state", state);
        claims.set("dcql_query", dcql(p));
        claims.putObject("client_metadata").putObject("vp_formats_supported").putObject("dc+sd-jwt");
        // signed once, here: fetching it is open to anyone who has the link and must not reach the security module
        String request;
        try {
            request = Jws.sign(Jwk.JSON.createObjectNode().put("typ", REQUEST_TYP).put("kid", keyId()), claims, signer);
        } catch (IllegalStateException e) {   // the security module: there are no unsigned requests to fall back to
            throw new Mandates.Problem(503, "the request cannot be signed now");
        }
        db.tx(c -> {
            try (PreparedStatement s = c.prepareStatement("INSERT INTO vc_oid4vp (id, purpose, nonce, state, redirect_uri, created_at, request, status) VALUES (?,?,?,?,?,?,?,'pending')")) {
                s.setString(1, id);
                s.setString(2, purposeName);
                s.setString(3, nonce);
                s.setString(4, state);
                s.setString(5, redirectUri == null || redirectUri.isEmpty() ? null : redirectUri);
                s.setLong(6, t);
                s.setString(7, request);
                s.executeUpdate();
            }
            return null;
        });
        return new Created(id, clientId(), "openid4vp://?" + q("client_id", clientId()) + "&" + q("request_uri", requestUri(id)), t + TTL_SECONDS);
    }

    /** The signed request behind {@code request_uri} (RFC 9101), while it can still be answered. */
    public String requestObject(String id) {
        long t = now.getAsLong();
        String jwt = db.tx(c -> {
            try (PreparedStatement s = c.prepareStatement("SELECT request FROM vc_oid4vp WHERE id = ? AND status = 'pending' AND created_at >= ?")) {
                s.setString(1, id);
                s.setLong(2, t - TTL_SECONDS);
                try (ResultSet r = s.executeQuery()) { return r.next() ? r.getString(1) : null; }
            }
        });
        if (jwt == null) throw new WalletError(404, "invalid_request", "no open request " + id);
        return jwt;
    }

    private static String q(String k, String v) { return k + "=" + URLEncoder.encode(v, StandardCharsets.UTF_8); }

    private record Row(String purpose, String nonce, String state, String redirectUri, long createdAt, String status, String codeHash, String result, String error) {}

    private static Row row(java.sql.Connection c, String id, boolean lock) throws java.sql.SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT purpose, nonce, state, redirect_uri, created_at, status, response_code_hash, result, error FROM vc_oid4vp WHERE id = ?" + (lock ? " FOR UPDATE" : ""))) {
            s.setString(1, id);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) return null;
                return new Row(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getLong(5), r.getString(6), r.getString(7), r.getString(8), r.getString(9));
            }
        }
    }

    /** OAuth-style error for the wallet (OpenID4VP 8.5); the HTTP status the resource answers with. */
    public static final class WalletError extends RuntimeException {
        public final int status;
        public final String error;

        WalletError(int status, String error, String description) {
            super(description);
            this.status = status;
            this.error = error;
        }
    }

    /**
     * The wallet's direct_post (OpenID4VP 8.2): form parameters {@code vp_token} and {@code state}, or {@code error}.
     * Returns the JSON body to answer with (200): {@code {}} or {@code {"redirect_uri": ...#response_code=...}}.
     */
    public ObjectNode respond(String id, Map<String, String> form) {
        long t = now.getAsLong();
        String state = form.get("state");
        // Settle the request first (one answer per request), verify outside the row lock, then record the outcome.
        Row r = db.tx(c -> {
            Row x = row(c, id, true);
            if (x == null) return null;
            if (!"pending".equals(x.status())) throw new WalletError(400, "invalid_request", "this request has already been answered");
            if (t > x.createdAt() + TTL_SECONDS) throw new WalletError(400, "invalid_request", "the request expired");   // recorded by result()
            if (state == null || !MessageDigest.isEqual(state.getBytes(StandardCharsets.US_ASCII), x.state().getBytes(StandardCharsets.US_ASCII)))
                throw new WalletError(400, "invalid_request", "state does not match the request");
            try (PreparedStatement s = c.prepareStatement("UPDATE vc_oid4vp SET status = 'answered' WHERE id = ? AND status = 'pending'")) {
                s.setString(1, id);
                if (s.executeUpdate() != 1) throw new WalletError(400, "invalid_request", "this request has already been answered");
            }
            return x;
        });
        if (r == null) throw new WalletError(404, "invalid_request", "unknown request");
        String code = token();
        String outcome, result = null, error = null;
        if (form.get("error") != null) {
            outcome = "declined";
            error = trim(form.get("error") + (form.get("error_description") == null ? "" : ": " + form.get("error_description")));
        } else {
            try {
                Ovse.Result v = ovse.verify("dc+sd-jwt", single(form.get("vp_token")), r.purpose(), r.nonce(), clientId());
                outcome = "verified";
                result = Jwk.JSON.valueToTree(v).toString();
            } catch (Mandates.Problem e) {
                outcome = "failed";
                error = trim(e.getMessage());
            }
        }
        String o = outcome, res = result, err = error;
        db.tx(c -> {
            finish(c, id, o, r.redirectUri() == null ? null : sha256(code), res, err);
            return null;
        });
        ObjectNode out = Jwk.JSON.createObjectNode();
        if (r.redirectUri() != null) out.put("redirect_uri", r.redirectUri() + "#response_code=" + code);
        if ("failed".equals(outcome)) throw new WalletError(400, "invalid_request", err);
        return out;
    }

    /** The single presentation in vp_token for the credential query (8.1: one, as {@code multiple} is not set). */
    static String single(String vpToken) {
        if (vpToken == null || vpToken.isBlank()) throw new Mandates.Problem(400, "vp_token is required");
        JsonNode n;
        try {
            n = Jwk.JSON.readTree(vpToken);
        } catch (java.io.IOException e) {
            throw new Mandates.Problem(400, "vp_token must be a JSON object keyed by the credential query id");
        }
        JsonNode a = n == null ? null : n.get(QUERY_ID);
        if (a == null || !a.isArray() || a.size() != 1 || !a.get(0).isTextual())
            throw new Mandates.Problem(400, "vp_token must hold exactly one presentation for \"" + QUERY_ID + "\"");
        List<String> others = new ArrayList<>();
        n.fieldNames().forEachRemaining(f -> { if (!QUERY_ID.equals(f)) others.add(f); });
        if (!others.isEmpty()) throw new Mandates.Problem(400, "vp_token answers queries that were not asked: " + others);
        return a.get(0).asText();
    }

    private static void finish(java.sql.Connection c, String id, String status, String codeHash, String result, String error) throws java.sql.SQLException {
        try (PreparedStatement s = c.prepareStatement("UPDATE vc_oid4vp SET status = ?, response_code_hash = ?, result = ?, error = ? WHERE id = ?")) {
            s.setString(1, status);
            s.setString(2, codeHash);
            s.setString(3, result);
            s.setString(4, error);
            s.setString(5, id);
            s.executeUpdate();
        }
    }

    /**
     * The outcome for the relying party. Where the request had a redirect, the response code from it is required
     * (session fixation, OpenID4VP 14.2). The verified claims are handed over once, then dropped from the table.
     */
    public ObjectNode result(String id, String responseCode) {
        long t = now.getAsLong();
        return db.tx(c -> {
            Row r = row(c, id, true);
            if (r == null) throw new Mandates.Problem(404, "unknown request");
            String status = r.status();
            if (("pending".equals(status)) && t > r.createdAt() + TTL_SECONDS) {
                finish(c, id, "expired", null, null, "the request expired");
                status = "expired";
            }
            ObjectNode out = Jwk.JSON.createObjectNode().put("request_id", id).put("purpose", r.purpose()).put("status", status);
            if (r.error() != null) out.put("error", r.error());
            if ("verified".equals(status)) {
                if (r.codeHash() != null && (responseCode == null || !MessageDigest.isEqual(sha256(responseCode).getBytes(StandardCharsets.US_ASCII),
                        r.codeHash().getBytes(StandardCharsets.US_ASCII))))
                    throw new Mandates.Problem(403, "response_code does not match");
                if (r.result() == null) throw new Mandates.Problem(410, "the result has already been collected");
                try {
                    out.set("result", Jwk.JSON.readTree(r.result()));
                } catch (java.io.IOException e) {
                    throw new IllegalStateException(e);
                }
                try (PreparedStatement s = c.prepareStatement("UPDATE vc_oid4vp SET result = NULL WHERE id = ?")) {
                    s.setString(1, id);
                    s.executeUpdate();
                }
            }
            return out;
        });
    }

    private static String trim(String s) { return s == null ? null : s.length() > 300 ? s.substring(0, 300) : s; }

    private static String sha256(String s) {
        try {
            return B64.enc(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.US_ASCII)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
