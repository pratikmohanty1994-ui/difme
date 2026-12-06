package dev.difme.vc.issuer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import dev.difme.vc.mandate.Mandates;
import dev.difme.vc.ovse.AadhaarGuard;
import dev.difme.vc.status.StatusList;
import dev.difme.vc.store.Db;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * A thin OpenID4VCI 1.0 issuer (final, 16 September 2025) for the pre-authorized code flow, acting as its own
 * authorization server. A DIFME flow (the bank app after account opening, the MF vertical after a folio is created)
 * makes an offer with the claims; the holder's wallet fetches it by reference, redeems the single-use
 * pre-authorized code (plus the transaction code when the offer has one) at the token endpoint, takes a {@code c_nonce}
 * from the nonce endpoint, and proves possession of its key with one {@code openid4vci-proof+jwt} (Appendix F.1: ES256,
 * {@code jwk} header, {@code aud} the issuer, the nonce, no {@code iss} for anonymous access). An offer can be
 * deferred: the credential request then answers 202 with a {@code transaction_id} until the flow marks the offer ready
 * (e.g. once KYC completes). Claims are held only until issuance.
 */
public final class Oid4vci {
    public static final String PRE_AUTH = "urn:ietf:params:oauth:grant-type:pre-authorized_code";
    public static final String PROOF_TYP = "openid4vci-proof+jwt";

    public record Config(String issuer, int statusListId, int statusListSize, long offerTtl, long tokenTtl, long nonceTtl, long proofSkew, int interval) {
        public String statusUri() { return issuer + "/status/" + statusListId; }
    }

    /** An OAuth / OpenID4VCI error: {@code {"error", "error_description"}} with its HTTP status. */
    public static final class Error extends RuntimeException {
        public final int status;
        public final String error;
        public Error(int status, String error, String description) {
            super(description);
            this.status = status;
            this.error = error;
        }
        public ObjectNode body() {
            ObjectNode o = Jwk.JSON.createObjectNode().put("error", error);
            if (getMessage() != null) o.put("error_description", getMessage());
            return o;
        }
    }

    public record Offer(String offer_id, String credential_offer_uri, String offer_link, String tx_code, ObjectNode credential_offer) {}

    /** 200 with {@code credentials} or 202 with {@code transaction_id}. */
    public record Answer(int status, ObjectNode body) {}

    private static final SecureRandom RNG = new SecureRandom();
    private final Db db;
    private final IssuerPort port;
    private final DigiLockerPort digilocker;
    private final LongSupplier now;
    private final Config cfg;

    public Oid4vci(Db db, IssuerPort port, DigiLockerPort digilocker, LongSupplier nowSeconds, Config cfg) {
        this.db = db;
        this.port = port;
        this.digilocker = digilocker;
        this.now = nowSeconds;
        this.cfg = cfg;
        db.tx(c -> {
            try (var s = c.createStatement()) {
                s.execute("""
                        CREATE TABLE IF NOT EXISTS vc_vci_offer (
                          id VARCHAR(36) PRIMARY KEY, config_id VARCHAR(64) NOT NULL, claims TEXT, code_hash VARCHAR(64) NOT NULL UNIQUE,
                          tx_hash VARCHAR(64), tx_attempts INT NOT NULL, state VARCHAR(10) NOT NULL, ready BOOLEAN NOT NULL,
                          digilocker BOOLEAN NOT NULL, created_at BIGINT NOT NULL, exp BIGINT NOT NULL)""");
                s.execute("CREATE TABLE IF NOT EXISTS vc_vci_token (hash VARCHAR(64) PRIMARY KEY, offer_id VARCHAR(36) NOT NULL, exp BIGINT NOT NULL)");
                s.execute("CREATE TABLE IF NOT EXISTS vc_vci_nonce (nonce VARCHAR(64) PRIMARY KEY, exp BIGINT NOT NULL)");
                s.execute("""
                        CREATE TABLE IF NOT EXISTS vc_vci_credential (
                          id VARCHAR(36) PRIMARY KEY, offer_id VARCHAR(36) NOT NULL UNIQUE, config_id VARCHAR(64) NOT NULL,
                          status_list INT NOT NULL, status_idx INT NOT NULL, status INT NOT NULL, holder_jwk TEXT NOT NULL,
                          transaction_id VARCHAR(64) UNIQUE, notification_id VARCHAR(64) UNIQUE, last_event VARCHAR(32),
                          issued_at BIGINT, digilocker_ref VARCHAR(80), UNIQUE (status_list, status_idx))""");
            }
            return null;
        });
    }

    public String issuer() { return cfg.issuer(); }

    // --------------------------------------------------------------------------------------------------- metadata

    /** Credential Issuer Metadata (§12.2.4); the issuer is its own authorization server. */
    public ObjectNode metadata() {
        String b = cfg.issuer();
        ObjectNode m = Jwk.JSON.createObjectNode().put("credential_issuer", b).put("credential_endpoint", b + "/oid4vci/credential")
                .put("nonce_endpoint", b + "/oid4vci/nonce").put("deferred_credential_endpoint", b + "/oid4vci/deferred")
                .put("notification_endpoint", b + "/oid4vci/notification");
        m.putArray("display").addObject().put("name", "DIFME").put("locale", "en");
        ObjectNode cs = m.putObject("credential_configurations_supported");
        CredentialTypes.ALL.values().forEach(t -> cs.set(t.id(), CredentialTypes.configuration(t, b)));
        return m;
    }

    /** Authorization server metadata (RFC 8414) for the pre-authorized code grant only. */
    public ObjectNode authorizationServerMetadata() {
        ObjectNode m = Jwk.JSON.createObjectNode().put("issuer", cfg.issuer()).put("token_endpoint", cfg.issuer() + "/oid4vci/token")
                .put("pre-authorized_grant_anonymous_access_supported", true);
        m.putArray("grant_types_supported").add(PRE_AUTH);
        m.putArray("response_types_supported");
        m.putArray("token_endpoint_auth_methods_supported").add("none");
        return m;
    }

    // ------------------------------------------------------------------------------------------------------ offers

    /** Makes an offer (a DIFME flow, never the wallet). {@code txCode}: a 6-digit code the flow hands the human separately. */
    public Offer createOffer(String configId, JsonNode claims, boolean txCode, boolean deferred, boolean pushToDigiLocker) {
        CredentialTypes.Type t = CredentialTypes.ALL.get(configId);
        if (t == null) throw new Mandates.Problem(422, "unknown credential configuration " + configId);
        List<String> errs = CredentialTypes.check(t, claims);
        if (!errs.isEmpty()) throw new Mandates.Problem(422, String.join("; ", errs));
        if (AadhaarGuard.matches(claims)) throw new Mandates.Problem(422, "claims: a value shaped like an Aadhaar number is refused");
        String id = Mandates.uuid7(), code = random(32), tx = txCode ? String.format("%06d", RNG.nextInt(1_000_000)) : null;
        long t0 = now.getAsLong();
        db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("""
                    INSERT INTO vc_vci_offer (id, config_id, claims, code_hash, tx_hash, tx_attempts, state, ready, digilocker, created_at, exp)
                    VALUES (?,?,?,?,?,0,'offered',?,?,?,?)""")) {
                p.setString(1, id);
                p.setString(2, configId);
                p.setString(3, claims.toString());
                p.setString(4, hash(code));
                p.setString(5, tx == null ? null : hash(id + ":" + tx));
                p.setBoolean(6, !deferred);
                p.setBoolean(7, pushToDigiLocker);
                p.setLong(8, t0);
                p.setLong(9, t0 + cfg.offerTtl());
                p.executeUpdate();
            }
            return null;
        });
        String uri = cfg.issuer() + "/oid4vci/offers/" + id;
        return new Offer(id, uri, "openid-credential-offer://?credential_offer_uri=" + URLEncoder.encode(uri, StandardCharsets.UTF_8), tx,
                offerBody(configId, code, tx != null));
    }

    /** The offer by reference (§4.1.3). It carries the pre-authorized code, so it is answered only while unredeemed. */
    public ObjectNode offer(String id) {
        return db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT config_id, state, exp, tx_hash FROM vc_vci_offer WHERE id = ?")) {
                p.setString(1, id);
                try (ResultSet r = p.executeQuery()) {
                    if (!r.next() || !r.getString(2).equals("offered") || now.getAsLong() > r.getLong(3)) throw new Mandates.Problem(404, "no open offer " + id);
                    // the code is stored only as a hash: re-mint it for this fetch, so a code exists in one answer at a time
                    String code = random(32);
                    try (PreparedStatement u = c.prepareStatement("UPDATE vc_vci_offer SET code_hash = ? WHERE id = ?")) {
                        u.setString(1, hash(code));
                        u.setString(2, id);
                        u.executeUpdate();
                    }
                    return offerBody(r.getString(1), code, r.getString(4) != null);
                }
            }
        });
    }

    private ObjectNode offerBody(String configId, String code, boolean tx) {
        ObjectNode o = Jwk.JSON.createObjectNode().put("credential_issuer", cfg.issuer());
        o.putArray("credential_configuration_ids").add(configId);
        ObjectNode g = o.putObject("grants").putObject(PRE_AUTH).put("pre-authorized_code", code);
        if (tx) g.putObject("tx_code").put("input_mode", "numeric").put("length", 6).put("description", "The code shown in your bank app");
        return o;
    }

    /** A deferred offer becomes issuable; {@code claims}, when given, replace the offered ones (checked again). */
    public void ready(String offerId, JsonNode claims) {
        db.tx(c -> {
            String config;
            try (PreparedStatement p = c.prepareStatement("SELECT config_id, state FROM vc_vci_offer WHERE id = ?")) {
                p.setString(1, offerId);
                try (ResultSet r = p.executeQuery()) {
                    if (!r.next()) throw new Mandates.Problem(404, "no offer " + offerId);
                    if (r.getString(2).equals("issued") || r.getString(2).equals("burned")) throw new Mandates.Problem(409, "offer is " + r.getString(2));
                    config = r.getString(1);
                }
            }
            if (claims != null) {
                List<String> errs = CredentialTypes.check(CredentialTypes.ALL.get(config), claims);
                if (!errs.isEmpty()) throw new Mandates.Problem(422, String.join("; ", errs));
                if (AadhaarGuard.matches(claims)) throw new Mandates.Problem(422, "claims: a value shaped like an Aadhaar number is refused");
            }
            try (PreparedStatement p = c.prepareStatement("UPDATE vc_vci_offer SET ready = TRUE, claims = COALESCE(?, claims) WHERE id = ?")) {
                p.setString(1, claims == null ? null : claims.toString());
                p.setString(2, offerId);
                p.executeUpdate();
            }
            return null;
        });
    }

    // ------------------------------------------------------------------------------------------------------- token

    /** Token endpoint, pre-authorized code grant (§6.1): one redemption per code; three wrong transaction codes burn the offer. */
    public ObjectNode token(String grantType, String code, String txCode) {
        if (!PRE_AUTH.equals(grantType)) throw new Error(400, "unsupported_grant_type", "only the pre-authorized code grant");
        if (code == null || code.isBlank()) throw new Error(400, "invalid_request", "pre-authorized_code is required");
        long t = now.getAsLong();
        String token = random(32);
        return db.tx(c -> {
            String id, txHash;
            int attempts;
            try (PreparedStatement p = c.prepareStatement("SELECT id, tx_hash, tx_attempts, state, exp FROM vc_vci_offer WHERE code_hash = ? FOR UPDATE")) {
                p.setString(1, hash(code));
                try (ResultSet r = p.executeQuery()) {
                    if (!r.next() || !r.getString(4).equals("offered") || t > r.getLong(5)) throw new Error(400, "invalid_grant", "unknown, used or expired pre-authorized code");
                    id = r.getString(1);
                    txHash = r.getString(2);
                    attempts = r.getInt(3);
                }
            }
            if (txHash != null && (txCode == null || !txHash.equals(hash(id + ":" + txCode)))) {
                try (PreparedStatement p = c.prepareStatement("UPDATE vc_vci_offer SET tx_attempts = tx_attempts + 1, state = CASE WHEN tx_attempts + 1 >= 3 THEN 'burned' ELSE state END WHERE id = ?")) {
                    p.setString(1, id);
                    p.executeUpdate();
                }
                c.commit();
                throw new Error(400, "invalid_grant", attempts + 1 >= 3 ? "wrong tx_code; the offer is withdrawn" : "wrong tx_code");
            }
            try (PreparedStatement p = c.prepareStatement("UPDATE vc_vci_offer SET state = 'redeemed' WHERE id = ? AND state = 'offered'")) {
                p.setString(1, id);
                if (p.executeUpdate() != 1) throw new Error(400, "invalid_grant", "pre-authorized code already used");
            }
            try (PreparedStatement p = c.prepareStatement("INSERT INTO vc_vci_token (hash, offer_id, exp) VALUES (?,?,?)")) {
                p.setString(1, hash(token));
                p.setString(2, id);
                p.setLong(3, t + cfg.tokenTtl());
                p.executeUpdate();
            }
            return Jwk.JSON.createObjectNode().put("access_token", token).put("token_type", "Bearer").put("expires_in", cfg.tokenTtl());
        });
    }

    // ------------------------------------------------------------------------------------------------------- nonce

    public String nonce() {
        String n = random(24);
        long t = now.getAsLong();
        db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("INSERT INTO vc_vci_nonce (nonce, exp) VALUES (?,?)")) {
                p.setString(1, n);
                p.setLong(2, t + cfg.nonceTtl());
                p.executeUpdate();
            }
            try (PreparedStatement p = c.prepareStatement("DELETE FROM vc_vci_nonce WHERE exp < ?")) {
                p.setLong(1, t - 60);
                p.executeUpdate();
            }
            return null;
        });
        return n;
    }

    // -------------------------------------------------------------------------------------------------- credential

    /** Credential endpoint (§8). {@code bearer} is the access token from the Authorization header. */
    public Answer credential(String bearer, JsonNode req) {
        String offerId = offerFor(bearer);
        if (req == null || !req.isObject()) throw new Error(400, "invalid_credential_request", "a JSON object is required");
        if (req.has("credential_response_encryption")) throw new Error(400, "invalid_encryption_parameters", "response encryption is not offered");
        boolean byId = req.has("credential_identifier"), byConfig = req.has("credential_configuration_id");
        if (byId == byConfig) throw new Error(400, "invalid_credential_request", "exactly one of credential_identifier and credential_configuration_id");
        if (byId) throw new Error(400, "unknown_credential_identifier", "this issuer returns no credential identifiers");
        String configId = req.path("credential_configuration_id").asText("");
        if (!CredentialTypes.ALL.containsKey(configId)) throw new Error(400, "unknown_credential_configuration", configId);
        JsonNode proofs = req.path("proofs");
        if (!proofs.isObject() || proofs.size() != 1 || !proofs.path("jwt").isArray()) throw new Error(400, "invalid_proof", "proofs: one jwt array is required");
        if (proofs.path("jwt").size() != 1) throw new Error(400, "invalid_proof", "batch issuance is not offered: one proof");
        JsonNode holder = proof(proofs.path("jwt").get(0).asText(""));
        long t = now.getAsLong();
        return db.tx(c -> {
            String[] o = lockOffer(c, offerId);
            if (!o[0].equals(configId)) throw new Error(400, "credential_request_denied", "the offer is for " + o[0]);
            if (!o[1].equals("redeemed")) throw new Error(400, "credential_request_denied", "already requested with this token");
            String credId = Mandates.uuid7();
            int idx = allocate(c, credId, offerId, configId, holder);
            try (PreparedStatement p = c.prepareStatement("UPDATE vc_vci_offer SET state = 'requested' WHERE id = ?")) {
                p.setString(1, offerId);
                p.executeUpdate();
            }
            if (!Boolean.parseBoolean(o[2])) {
                String txn = random(24);
                try (PreparedStatement p = c.prepareStatement("UPDATE vc_vci_credential SET transaction_id = ? WHERE id = ?")) {
                    p.setString(1, txn);
                    p.setString(2, credId);
                    p.executeUpdate();
                }
                return pending(txn);
            }
            return issue(c, credId, offerId, configId, o[3], holder, idx, t, Boolean.parseBoolean(o[4]));
        });
    }

    /** Deferred credential endpoint (§9): 202 with the same transaction_id while pending; a transaction issues once. */
    public Answer deferred(String bearer, JsonNode req) {
        String offerId = offerFor(bearer);
        String txn = req == null ? "" : req.path("transaction_id").asText("");
        long t = now.getAsLong();
        return db.tx(c -> {
            String credId, configId, holder;
            int idx;
            try (PreparedStatement p = c.prepareStatement("SELECT id, config_id, holder_jwk, status_idx, issued_at FROM vc_vci_credential WHERE transaction_id = ? AND offer_id = ?")) {
                p.setString(1, txn);
                p.setString(2, offerId);
                try (ResultSet r = p.executeQuery()) {
                    if (!r.next() || r.getObject(5) != null) throw new Error(400, "invalid_transaction_id", "unknown or already used transaction_id");
                    credId = r.getString(1);
                    configId = r.getString(2);
                    holder = r.getString(3);
                    idx = r.getInt(4);
                }
            }
            String[] o = lockOffer(c, offerId);
            if (o[1].equals("burned")) throw new Error(400, "credential_request_denied", "the offer was withdrawn");
            if (!Boolean.parseBoolean(o[2])) return pending(txn);
            return issue(c, credId, offerId, configId, o[3], read(holder), idx, t, Boolean.parseBoolean(o[4]));
        });
    }

    /** Notification endpoint (§11): idempotent; the last event is kept. */
    public void notification(String bearer, JsonNode req) {
        String offerId = offerFor(bearer);
        String nid = req == null ? "" : req.path("notification_id").asText("");
        String ev = req == null ? "" : req.path("event").asText("");
        if (nid.isEmpty() || !List.of("credential_accepted", "credential_failure", "credential_deleted").contains(ev))
            throw new Error(400, "invalid_notification_request", "notification_id and a known event are required");
        db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("UPDATE vc_vci_credential SET last_event = ? WHERE notification_id = ? AND offer_id = ?")) {
                p.setString(1, ev);
                p.setString(2, nid);
                p.setString(3, offerId);
                if (p.executeUpdate() != 1) throw new Error(400, "invalid_notification_id", "unknown notification_id");
            }
            return null;
        });
    }

    /** Sets an issued credential's status (VALID, INVALID = revoked, SUSPENDED); INVALID is final. */
    public void setStatus(String credentialId, int status) {
        if (status != StatusList.VALID && status != StatusList.INVALID && status != StatusList.SUSPENDED) throw new Mandates.Problem(400, "status");
        db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("UPDATE vc_vci_credential SET status = ? WHERE id = ? AND status <> ? AND issued_at IS NOT NULL")) {
                p.setInt(1, status);
                p.setString(2, credentialId);
                p.setInt(3, StatusList.INVALID);
                if (p.executeUpdate() == 1) return null;
            }
            try (PreparedStatement p = c.prepareStatement("SELECT status FROM vc_vci_credential WHERE id = ? AND issued_at IS NOT NULL")) {
                p.setString(1, credentialId);
                try (ResultSet r = p.executeQuery()) {
                    if (!r.next()) throw new Mandates.Problem(404, "no credential " + credentialId);
                    if (r.getInt(1) != status) throw new Mandates.Problem(409, "the credential is revoked");
                }
            }
            return null;
        });
    }

    public StatusList statusList(int listId) {
        if (listId != cfg.statusListId()) throw new Mandates.Problem(404, "no status list " + listId);
        return db.tx(c -> {
            StatusList l = new StatusList(cfg.statusListSize(), 2);
            try (PreparedStatement p = c.prepareStatement("SELECT status_idx, status FROM vc_vci_credential WHERE status_list = ? AND status <> 0")) {
                p.setInt(1, listId);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) l.set(r.getInt(1), r.getInt(2));
                }
            }
            return l;
        });
    }

    public String statusUri() { return cfg.statusUri(); }

    // ------------------------------------------------------------------------------------------------------ internal

    private Answer pending(String txn) {
        return new Answer(202, Jwk.JSON.createObjectNode().put("transaction_id", txn).put("interval", cfg.interval()));
    }

    private Answer issue(Connection c, String credId, String offerId, String configId, String claimsJson, JsonNode holder, int idx, long t,
                         boolean push) throws SQLException {
        CredentialTypes.Type type = CredentialTypes.ALL.get(configId);
        ObjectNode claims = (ObjectNode) read(claimsJson);
        String cred = port.issue(credId, type, claims, holder, new IssuerPort.Status(cfg.statusUri(), idx), t, t + type.validityDays() * 86400L);
        String nid = random(16);
        String ref = push ? digilocker.push(type.id(), cfg.issuer() + "/credentials/" + credId, B64.sha256b64(cred)) : null;
        try (PreparedStatement p = c.prepareStatement("UPDATE vc_vci_credential SET issued_at = ?, notification_id = ?, digilocker_ref = ? WHERE id = ?")) {
            p.setLong(1, t);
            p.setString(2, nid);
            p.setString(3, ref);
            p.setString(4, credId);
            p.executeUpdate();
        }
        try (PreparedStatement p = c.prepareStatement("UPDATE vc_vci_offer SET state = 'issued', claims = NULL WHERE id = ?")) {
            p.setString(1, offerId);
            p.executeUpdate();
        }
        ObjectNode body = Jwk.JSON.createObjectNode();
        body.putArray("credentials").addObject().put("credential", cred);
        body.put("notification_id", nid);
        return new Answer(200, body);
    }

    /** {config_id, state, ready, claims, digilocker}. */
    private String[] lockOffer(Connection c, String offerId) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT config_id, state, ready, claims, digilocker FROM vc_vci_offer WHERE id = ? FOR UPDATE")) {
            p.setString(1, offerId);
            try (ResultSet r = p.executeQuery()) {
                if (!r.next()) throw new Error(400, "credential_request_denied", "offer gone");
                return new String[] {r.getString(1), r.getString(2), Boolean.toString(r.getBoolean(3)), r.getString(4), Boolean.toString(r.getBoolean(5))};
            }
        }
    }

    /** A random free index in the credential status list (random, so an index says nothing about issue order). */
    private int allocate(Connection c, String credId, String offerId, String configId, JsonNode holder) throws SQLException {
        for (int i = 0; i < 32; i++) {
            int idx = RNG.nextInt(cfg.statusListSize());
            java.sql.Savepoint sp = c.setSavepoint();
            try (PreparedStatement p = c.prepareStatement("""
                    INSERT INTO vc_vci_credential (id, offer_id, config_id, status_list, status_idx, status, holder_jwk) VALUES (?,?,?,?,?,0,?)""")) {
                p.setString(1, credId);
                p.setString(2, offerId);
                p.setString(3, configId);
                p.setInt(4, cfg.statusListId());
                p.setInt(5, idx);
                p.setString(6, holder.toString());
                p.executeUpdate();
                c.releaseSavepoint(sp);
                return idx;
            } catch (SQLException e) {
                if (!Db.duplicate(e)) throw e;
                c.rollback(sp);
            }
        }
        throw new Error(400, "credential_request_denied", "status list full");
    }

    private String offerFor(String bearer) {
        if (bearer == null || bearer.isBlank()) throw new Error(401, "invalid_token", "a Bearer access token is required");
        long t = now.getAsLong();
        return db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT offer_id, exp FROM vc_vci_token WHERE hash = ?")) {
                p.setString(1, hash(bearer));
                try (ResultSet r = p.executeQuery()) {
                    if (!r.next() || t > r.getLong(2)) throw new Error(401, "invalid_token", "unknown or expired access token");
                    return r.getString(1);
                }
            }
        });
    }

    /** Checks one key proof (Appendix F.1) and spends its nonce; returns the holder's public JWK. */
    JsonNode proof(String jwt) {
        String[] parts = jwt.split("\\.");
        if (parts.length != 3) throw new Error(400, "invalid_proof", "not a compact JWS");
        ObjectNode h;
        try {
            h = (ObjectNode) Jwk.JSON.readTree(B64.decStr(parts[0]));
        } catch (Exception e) {
            throw new Error(400, "invalid_proof", "unreadable header");
        }
        if (!PROOF_TYP.equals(h.path("typ").asText())) throw new Error(400, "invalid_proof", "typ must be " + PROOF_TYP);
        if (!"ES256".equals(h.path("alg").asText())) throw new Error(400, "invalid_proof", "alg must be ES256");
        if (h.has("kid") || h.has("x5c") || !h.path("jwk").isObject()) throw new Error(400, "invalid_proof", "the key goes in jwk (no kid, no x5c)");
        JsonNode jwk = h.path("jwk");
        if (jwk.has("d")) throw new Error(400, "invalid_proof", "jwk carries a private key");
        Jws.Parsed v;
        try {
            v = Jws.verify(jwt, Jwk.toKey(jwk));
        } catch (IllegalArgumentException e) {
            throw new Error(400, "invalid_proof", e.getMessage());
        }
        ObjectNode p = v.payload();
        if (!cfg.issuer().equals(p.path("aud").asText())) throw new Error(400, "invalid_proof", "aud must be " + cfg.issuer());
        if (p.has("iss")) throw new Error(400, "invalid_proof", "iss must be omitted for anonymous pre-authorized access");
        long t = now.getAsLong(), iat = p.path("iat").asLong(-1);
        if (!p.path("iat").isNumber() || iat > t + cfg.proofSkew() || iat < t - cfg.nonceTtl()) throw new Error(400, "invalid_proof", "iat");
        String nonce = p.path("nonce").asText("");
        boolean spent = db.tx(c -> {
            try (PreparedStatement q = c.prepareStatement("DELETE FROM vc_vci_nonce WHERE nonce = ? AND exp >= ?")) {
                q.setString(1, nonce);
                q.setLong(2, t);
                return q.executeUpdate() == 1;
            }
        });
        if (!spent) throw new Error(400, "invalid_nonce", "unknown, used or expired c_nonce; fetch a new one");
        return jwk;
    }

    static String random(int bytes) {
        byte[] b = new byte[bytes];
        RNG.nextBytes(b);
        return B64.enc(b);
    }

    static String hash(String s) { return B64.enc(B64.sha256(s.getBytes(StandardCharsets.UTF_8))); }

    static JsonNode read(String s) {
        try {
            return Jwk.JSON.readTree(s);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
