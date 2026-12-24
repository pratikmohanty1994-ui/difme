package dev.difme.openfinance.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.exchange.rails.A2AMandateRail;
import dev.difme.openfinance.fapi.OAuthError;
import dev.difme.openfinance.ports.Ports;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Jcs;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.schema.Schemas;
import dev.difme.vc.store.Ids;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.LongSupplier;

/**
 * Authorization: an agent pushes a rich request (RFC 9126, RFC 9396), the customer approves it on the trusted surface,
 * and the agent exchanges the code for tokens bound to its key (RFC 9449). A grant is either read or write. A write is
 * never folded into a read grant: it takes a {@code replace} the customer approves afresh, seeing that it is an upgrade
 * ({@code ReadToWriteRequiresEscalation}, specs/tla/DelegatedMandateLifecycle.tla). Every approval raises the grant's
 * version, and codes and tokens of an earlier version stop working, so a token issued for reading never writes.
 */
public final class Grants {
    static final String URI = "urn:ietf:params:oauth:request_uri:";
    static final String DETAILS = Schemas.BASE + "difme.openfinance.authorization-details.v1.json";
    static final long DAY = 86400;
    /**
     * Stands where an agent's DPoP thumbprint would (and can never be one) for an assistant: a public client that can keep
     * no key. Its tokens are bearer tokens for the commerce engine alone, its refresh tokens work once, and its grants hold
     * one payment mandate in which the customer confirms every payment.
     */
    public static final String ASSISTANT = "assistant";

    /** requestSeconds: how long the customer has to answer (FAPI 2.0: under 600). */
    public record Config(String issuer, long requestSeconds, long codeSeconds, long accessSeconds, long readDays, long serviceDays) {}

    private final Store store;
    private final Schemas schemas;
    private final Ports.Surface surface;
    private final A2AMandateRail rail;
    private final Config cfg;
    private final LongSupplier now;

    public Grants(Store store, Schemas schemas, Ports.Surface surface, A2AMandateRail rail, Config cfg, LongSupplier now) {
        this.store = store;
        this.schemas = schemas;
        this.surface = surface;
        this.rail = rail;
        this.cfg = cfg;
        this.now = now;
    }

    public Config config() { return cfg; }

    static String hash(String secret) { return B64.enc(B64.sha256(secret.getBytes(StandardCharsets.UTF_8))); }

    static String jcs(JsonNode n) { return B64.enc(B64.sha256(Jcs.canonicalize(n).getBytes(StandardCharsets.UTF_8))); }

    static String level(JsonNode details) { return "account_read".equals(details.path(0).path("type").asText()) ? "read" : "write"; }

    /** The customer's reference on the rail: a digest, never the account. */
    static String owner(String customer) { return "cust:" + hash(customer).substring(0, 32); }

    // ---------------------------------------------------------------------------------------------- the agent asks

    public record Pushed(String requestUri, long expiresIn) {}

    public Pushed push(String clientId, String redirectUri, String challenge, String method, String responseType, String state, String detailsJson,
                       String action, String grantId, String jkt) {
        Store.Client client = store.client(clientId);
        if (!"code".equals(responseType)) throw OAuthError.request("response_type must be code");
        if (!"S256".equals(method) || challenge == null || !challenge.matches("[A-Za-z0-9_-]{43}")) throw OAuthError.request("PKCE with S256 is required");
        boolean known = false;
        for (JsonNode r : client.redirects()) known |= r.asText().equals(redirectUri);
        if (!known) throw OAuthError.request("redirect_uri is not registered for this client");
        if (state != null && state.length() > 500) throw OAuthError.request("state: at most 500 characters");
        JsonNode details;
        try {
            details = detailsJson == null ? null : Jwk.JSON.readTree(detailsJson);
        } catch (java.io.IOException e) {
            throw OAuthError.details("authorization_details is not JSON");
        }
        if (details == null || !details.isArray()) throw OAuthError.details("authorization_details: an array is required");
        List<String> errors = schemas.validate(DETAILS, details);
        if (!errors.isEmpty()) throw OAuthError.details(String.join("; ", errors.subList(0, Math.min(3, errors.size()))));
        long t = now.getAsLong();
        for (JsonNode d : details) {
            if (!d.path("type").asText().equals("payment_initiation")) continue;
            long end = d.path("not_after").asLong();
            if (end <= t + 60 || end > t + 366 * DAY) throw OAuthError.details("not_after: within a year from now");
            long per = d.path("per_payment_minor").asLong();
            boolean fits = d.path("rail").asText().equals("block") ? per <= d.path("block_minor").asLong()
                    : per <= d.path("per_period_minor").asLong() && d.path("per_period_minor").asLong() <= d.path("total_minor").asLong();
            if (!fits) throw OAuthError.details("limits: a smaller scope cannot allow more than a larger one");
        }
        String a = action == null ? "create" : action;
        if (!a.equals("create") && !a.equals("merge") && !a.equals("replace")) throw OAuthError.request("grant_management_action: create, merge or replace");
        if (a.equals("create") != (grantId == null)) throw OAuthError.request("grant_id goes with merge and replace, and only with them");
        if (grantId != null) {
            Store.Grant g = store.grant(grantId);
            if (g == null || !g.clientId().equals(clientId) || !g.live(t)) throw new OAuthError(400, "invalid_grant_id", "no such live grant of this client");
            if (a.equals("merge") && !g.level().equals(level(details)))
                throw OAuthError.details("a write is never folded into a read grant: ask with grant_management_action=replace, for the customer to approve on its own");
            if (a.equals("merge") && g.details().size() + details.size() > 8) throw OAuthError.details("a grant holds at most 8 details");
        }
        if (client.assistant() != jkt.equals(ASSISTANT)) throw OAuthError.client("not a client of this server");
        String id = Ids.uuid7(), uri = URI + id + "." + Ids.secret(32);
        store.db.tx(c -> Store.run(c, """
                INSERT INTO of_request (id, uri_hash, client_id, redirect_uri, challenge, jkt, client_state, details, action, grant_id, state, exp)
                VALUES (?,?,?,?,?,?,?,?,?,?,'OPEN',?)""", id, hash(uri), clientId, redirectUri, challenge, jkt, state, details.toString(), a, grantId, t + cfg.requestSeconds()));
        return new Pushed(uri, cfg.requestSeconds());
    }

    /** What an assistant may ask for is not its choice: the budget the operator registered it with, confirmed payment by payment. */
    public Pushed pushAssistant(String clientId, String redirectUri, String challenge, String method, String responseType, String state) {
        JsonNode b = store.client(clientId).budget();
        ArrayNode d = Jwk.JSON.createArrayNode();
        d.addObject().put("type", "payment_initiation").put("mode", "authorised").put("rail", "recurring").put("payee", "commerce-engine").put("category", "shopping")
                .put("currency", b.path("currency").asText()).put("per_payment_minor", b.path("per_payment_minor").asLong()).put("per_period_minor", b.path("per_month_minor").asLong())
                .put("period", "month").put("period_count", 100).put("total_minor", Math.multiplyExact(b.path("per_month_minor").asLong(), 12)).put("not_after", now.getAsLong() + b.path("days").asLong() * DAY);
        return push(clientId, redirectUri, challenge, method, responseType, state, d.toString(), null, null, ASSISTANT);
    }

    /** One customer's use of one assistant: the same after a new sign-in, and telling nothing of either. */
    public static String session(Store.Grant g) { return "assistant:" + hash(g.clientId() + "\n" + g.customer()).substring(0, 32); }

    // ------------------------------------------------------------------------------------------- the customer answers

    /** What the customer sees and signs; {@code digest} is the JCS SHA-256 of {@code statement}. */
    public record Approval(ObjectNode statement, String digest) {}

    /** The signed-in customer opens a request; from then on it is only theirs. */
    public Approval open(String clientId, String requestUri, String customer, String account) {
        return store.db.tx(c -> {
            Store.Request q = requestUri == null ? null : Store.requestByUri(c, hash(requestUri));
            if (q == null || !q.clientId().equals(clientId) || q.customer() != null && !q.customer().equals(customer)) throw gone();
            openOnly(q);
            if (q.grantId() != null) {
                Store.Grant g = Store.lockGrant(c, q.grantId());
                if (g == null || !g.customer().equals(customer)) throw gone();
            }
            Store.run(c, "UPDATE of_request SET customer = ?, account = ? WHERE id = ?", customer, account, q.id());
            return approval(c, q);
        });
    }

    private static Ports.Refused gone() { return new Ports.Refused(404, "no such request"); }

    private void openOnly(Store.Request q) {
        if (!q.state().equals("OPEN") || now.getAsLong() >= q.exp()) throw new Ports.Refused(409, "the request was answered or has expired");
    }

    private Approval approval(Connection c, Store.Request q) throws SQLException {
        String name = Store.one(c, r -> r.getString(1), "SELECT name FROM of_client WHERE id = ?", q.clientId());
        Store.Grant g = q.grantId() == null ? null : Store.lockGrant(c, q.grantId());
        String level = level(q.details());
        ObjectNode s = Jwk.JSON.createObjectNode().put("approval_id", q.id()).put("client_id", q.clientId()).put("client_name", name)
                .put("grant_management_action", q.action()).put("level", level).put("upgrade", g != null && !g.write() && level.equals("write"))
                .put("expires_at", q.exp());
        if (g != null) s.put("grant_id", g.id());
        s.set("authorization_details", q.details());
        return new Approval(s, jcs(s));
    }

    /** Where the customer's browser goes next: back to the agent, with the code or the refusal. */
    public record Answer(String redirect, String grantId) {}

    public Answer decide(String id, String customer, boolean approve, JsonNode holderJwk, String eventJws, String deviceEat) {
        record Asked(Store.Request q, Approval a) {}
        Asked asked = store.db.tx(c -> {
            Store.Request q = Store.requestById(c, id);
            if (q == null || !customer.equals(q.customer())) throw gone();
            openOnly(q);
            return new Asked(q, approval(c, q));
        });
        Store.Request q = asked.q();
        if (!approve) {
            store.db.tx(c -> { openOnly(Store.requestById(c, id)); return Store.run(c, "UPDATE of_request SET state = 'DECLINED' WHERE id = ?", id); });
            return new Answer(back(q, "error=access_denied"), null);
        }
        Ports.Confirmed ok = confirm("grant", id, asked.a().digest(), customer, holderJwk, eventJws, deviceEat);
        List<A2AMandateRail.Terms> terms = terms(q);
        long t = now.getAsLong();
        store.db.tx(c -> {
            for (A2AMandateRail.Terms m : terms) Store.run(c, "INSERT INTO of_mandate (id, state, at) VALUES (?,'NEW',?)", m.mandateId(), t);
            return null;
        });
        try {
            terms.forEach(rail::create);
            String code = Ids.secret(32);
            String grant = store.db.tx(c -> approve(c, q, ok, terms, code));
            endOnRail();
            return new Answer(back(q, "code=" + code), grant);
        } catch (RuntimeException e) {
            // no grant names these mandates, so they must not stay on the rail
            store.db.tx(c -> {
                for (A2AMandateRail.Terms m : terms) Store.run(c, "UPDATE of_mandate SET state = 'ENDING' WHERE id = ? AND state = 'NEW'", m.mandateId());
                return null;
            });
            endOnRail();
            if (e instanceof A2AMandateRail.Invalid) throw new Ports.Refused(422, "the rail did not take the mandate: " + e.getMessage());
            throw e;
        }
    }

    /** Checks the customer's confirmation; the first key that confirms is the customer's, and another is refused before it is spent. */
    Ports.Confirmed confirm(String action, String subject, String digest, String customer, JsonNode jwk, String eventJws, String deviceEat) {
        String jkt;
        try {
            Jwk.toKey(jwk);
            jkt = Jwk.thumbprint(jwk);
        } catch (IllegalArgumentException e) {
            throw new Ports.Refused(400, "holder_jwk: " + e.getMessage());
        }
        if (eventJws == null || deviceEat == null) throw new Ports.Refused(400, "surface_event: event_jws and device_eat are required");
        String had = store.db.tx(c -> Store.one(c, r -> r.getString(1), "SELECT holder_jkt FROM of_customer WHERE customer = ?", customer));
        if (had != null && !had.equals(jkt)) throw new Ports.Refused(403, "this is not the key you confirm with");
        Ports.Confirmed ok = surface.confirm(action, subject, digest, jwk, eventJws, deviceEat);
        if (!jkt.equals(ok.holderJkt())) throw new Ports.Refused(403, "confirmed by another key");
        String kept = store.db.tx(c -> {
            Store.run(c, "INSERT INTO of_customer (customer, holder_jkt, at) VALUES (?,?,?) ON CONFLICT DO NOTHING", customer, jkt, now.getAsLong());
            return Store.one(c, r -> r.getString(1), "SELECT holder_jkt FROM of_customer WHERE customer = ?", customer);
        });
        if (!jkt.equals(kept)) throw new Ports.Refused(403, "this is not the key you confirm with");
        return ok;
    }

    /** The mandates of one approval, under ids of their own: a second attempt never meets what the first one left. */
    private List<A2AMandateRail.Terms> terms(Store.Request q) {
        String attempt = Ids.uuid7();
        List<A2AMandateRail.Terms> out = new ArrayList<>();
        for (int i = 0; i < q.details().size(); i++) {
            JsonNode d = q.details().get(i);
            if (!d.path("type").asText().equals("payment_initiation")) continue;
            out.add(new A2AMandateRail.Terms(attempt + "-" + i, A2AMandateRail.Kind.valueOf(d.path("rail").asText().toUpperCase(Locale.ROOT)),
                    A2AMandateRail.Mode.valueOf(d.path("mode").asText().toUpperCase(Locale.ROOT)), owner(q.customer()), q.clientId(), d.path("payee").asText(),
                    d.path("category").asText(), d.path("currency").asText(),
                    new A2AMandateRail.Limits(d.path("per_payment_minor").asLong(), d.path("per_period_minor").asLong(), d.path("period_count").asInt(),
                            d.path("period").asText(null), d.path("total_minor").asLong()),
                    d.path("block_minor").asLong(), now.getAsLong(), d.path("not_after").asLong()));
        }
        return out;
    }

    private long expiry(JsonNode details, long t) {
        long exp = t;
        for (JsonNode d : details) {
            exp = Math.max(exp, switch (d.path("type").asText()) {
                case "payment_initiation" -> d.path("not_after").asLong();
                case "service_initiation" -> t + cfg.serviceDays() * DAY;
                default -> t + cfg.readDays() * DAY;
            });
        }
        return exp;
    }

    private String approve(Connection c, Store.Request asked, Ports.Confirmed ok, List<A2AMandateRail.Terms> terms, String code) throws SQLException {
        long t = now.getAsLong();
        Store.Request q = Store.requestById(c, asked.id());
        openOnly(q);
        String level = level(q.details()), id;
        int version;
        Store.Grant g;
        if (q.grantId() == null) {
            id = Ids.uuid7();
            version = 1;
            Store.run(c, """
                    INSERT INTO of_grant (id, client_id, customer, account, level, details, version, state, approval_id, surface_jti, created_at, updated_at, exp)
                    VALUES (?,?,?,?,?,?,1,'ACTIVE',?,?,?,?,?)""", id, q.clientId(), q.customer(), q.account(), level, q.details().toString(), q.id(), ok.jti(), t, t,
                    expiry(q.details(), t));
        } else {
            g = Store.lockGrant(c, q.grantId());
            if (g == null || !g.live(t)) throw new Ports.Refused(409, "the grant has ended");
            id = g.id();
            version = g.version() + 1;
            JsonNode details = q.details();
            long exp = expiry(details, t);
            if (q.action().equals("merge")) {
                if (!g.level().equals(level)) throw new Ports.Refused(409, "a write is never folded into a read grant");
                ArrayNode both = ((ArrayNode) g.details()).deepCopy();
                both.addAll((ArrayNode) details);
                if (both.size() > 8) throw new Ports.Refused(409, "a grant holds at most 8 details");
                details = both;
                exp = Math.max(exp, g.exp());
            } else {
                Store.run(c, "UPDATE of_mandate SET state = 'ENDING' WHERE grant_id = ? AND state = 'LIVE'", id);
            }
            Store.run(c, "UPDATE of_grant SET level = ?, details = ?, version = ?, approval_id = ?, surface_jti = ?, updated_at = ?, exp = ?, account = ? WHERE id = ?",
                    level, details.toString(), version, q.id(), ok.jti(), t, exp, q.account(), id);
        }
        for (A2AMandateRail.Terms m : terms)
            if (Store.run(c, "UPDATE of_mandate SET state = 'LIVE', grant_id = ? WHERE id = ? AND state = 'NEW'", id, m.mandateId()) != 1)
                throw new Ports.Refused(409, "the approval took too long; answer again");
        Store.run(c, "UPDATE of_request SET state = 'APPROVED' WHERE id = ?", q.id());
        Store.run(c, "INSERT INTO of_code (hash, grant_id, version, client_id, redirect_uri, challenge, jkt, exp, used) VALUES (?,?,?,?,?,?,?,?,FALSE)",
                hash(code), id, version, q.clientId(), q.redirectUri(), q.challenge(), q.jkt(), t + cfg.codeSeconds());
        Store.audit(c, Store.lockGrant(c, id), "customer", q.action().equals("create") ? "grant" : "grant_" + q.action(), q.id(), level.toUpperCase(Locale.ROOT), t);
        return id;
    }

    private String back(Store.Request q, String answer) {
        String s = q.clientState() == null ? "" : "&state=" + java.net.URLEncoder.encode(q.clientState(), StandardCharsets.UTF_8);
        return q.redirectUri() + (q.redirectUri().contains("?") ? "&" : "?") + answer + s + "&iss=" + java.net.URLEncoder.encode(issuer(q.jkt()), StandardCharsets.UTF_8);
    }

    /** Assistants have an authorization server of their own, with its own metadata: the agents' one allows less. */
    public String issuer(String jkt) { return cfg.issuer() + (jkt.equals(ASSISTANT) ? "/assistant" : ""); }

    // ----------------------------------------------------------------------------------------------------- tokens

    public record Tokens(String accessToken, long expiresIn, String refreshToken, String grantId, JsonNode details) {}

    public Tokens redeem(String clientId, String code, String redirectUri, String verifier, String jkt) {
        if (code == null || verifier == null || !verifier.matches("[A-Za-z0-9._~-]{43,128}")) throw OAuthError.request("code and code_verifier are required");
        long t = now.getAsLong();
        // a code used twice may have been stolen: what it gave is taken back, in a transaction that commits
        String reused = store.db.tx(c -> {
            Store.Code k = Store.code(c, hash(code));
            if (k == null || !k.used() || !k.clientId().equals(clientId)) return null;
            Store.run(c, "DELETE FROM of_token WHERE grant_id = ? AND version = ?", k.grantId(), k.version());
            return k.grantId();
        });
        if (reused != null) throw OAuthError.grant("the code was already used");
        return store.db.tx(c -> {
            Store.Code k = Store.code(c, hash(code));
            if (k == null || k.used() || t >= k.exp() || !k.clientId().equals(clientId)) throw OAuthError.grant("no such code");
            if (!k.redirectUri().equals(redirectUri)) throw OAuthError.grant("redirect_uri differs from the request's");
            if (!k.jkt().equals(jkt)) throw OAuthError.grant("the code is bound to another DPoP key");
            if (!B64.sha256b64(verifier).equals(k.challenge())) throw OAuthError.grant("code_verifier does not match");
            Store.Grant g = Store.lockGrant(c, k.grantId());
            if (g == null || !g.live(t) || g.version() != k.version()) throw OAuthError.grant("the grant has ended or changed");
            Store.run(c, "UPDATE of_code SET used = TRUE WHERE hash = ?", hash(code));
            String refresh = Ids.secret(32);
            Store.run(c, "INSERT INTO of_token (hash, kind, grant_id, version, jkt, exp) VALUES (?,'refresh',?,?,?,?)", hash(refresh), g.id(), g.version(), jkt, g.exp());
            return issue(c, g, jkt, refresh, t);
        });
    }

    public Tokens refresh(String clientId, String refresh, String jkt) {
        long t = now.getAsLong();
        if (refresh == null) throw OAuthError.request("refresh_token is required");
        // an assistant's refresh token used twice may have been stolen: what came of it is taken back, in a transaction that commits
        boolean reused = store.db.tx(c -> {
            Store.Token k = Store.token(c, hash(refresh));
            if (k == null || !k.kind().equals("spent")) return false;
            Store.run(c, "DELETE FROM of_token WHERE grant_id = ? AND version = ?", k.grantId(), k.version());
            return true;
        });
        if (reused) throw OAuthError.grant("the refresh token was already used");
        return store.db.tx(c -> {
            Store.Token k = Store.token(c, hash(refresh));
            if (k == null || !k.kind().equals("refresh") || t >= k.exp()) throw OAuthError.grant("no such refresh token");
            Store.Grant g = Store.lockGrant(c, k.grantId());
            if (g == null || !g.clientId().equals(clientId) || !g.live(t) || g.version() != k.version()) throw OAuthError.grant("the grant has ended or changed");
            if (!k.jkt().equals(jkt)) throw OAuthError.grant("the refresh token is bound to another DPoP key");
            if (!jkt.equals(ASSISTANT)) return issue(c, g, jkt, refresh, t);
            if (Store.run(c, "UPDATE of_token SET kind = 'spent' WHERE hash = ? AND kind = 'refresh'", hash(refresh)) != 1) throw OAuthError.grant("the refresh token was already used");
            String next = Ids.secret(32);
            Store.run(c, "INSERT INTO of_token (hash, kind, grant_id, version, jkt, exp) VALUES (?,'refresh',?,?,?,?)", hash(next), g.id(), g.version(), jkt, g.exp());
            return issue(c, g, jkt, next, t);
        });
    }

    private Tokens issue(Connection c, Store.Grant g, String jkt, String refresh, long t) throws SQLException {
        String access = Ids.secret(32);
        long exp = Math.min(t + cfg.accessSeconds(), g.exp());
        Store.run(c, "INSERT INTO of_token (hash, kind, grant_id, version, jkt, exp) VALUES (?,'access',?,?,?,?)", hash(access), g.id(), g.version(), jkt, exp);
        return new Tokens(access, exp - t, refresh, g.id(), g.details());
    }

    /** The live grant behind an access token, read afresh: a revocation takes effect with the next call. */
    public Store.Grant authenticate(String token, String jkt) {
        long t = now.getAsLong();
        return store.db.tx(c -> {
            Store.Token k = Store.token(c, hash(token));
            if (k == null || !k.kind().equals("access") || t >= k.exp()) throw OAuthError.token("unknown or expired access token");
            if (!k.jkt().equals(jkt)) throw OAuthError.token("the token is bound to another DPoP key");
            Store.Grant g = Store.lockGrant(c, k.grantId());
            if (g == null || !g.live(t) || g.version() != k.version()) throw OAuthError.token("the grant has ended or changed");
            return g;
        });
    }

    // --------------------------------------------------------------------------------------------------- revocation

    /** Ends a grant at once; the rail is told next, and again by the sweep until it has answered. */
    public void revoke(String grantId, String actor) {
        store.db.tx(c -> {
            Store.Grant g = Store.lockGrant(c, grantId);
            if (g == null || !g.state().equals("ACTIVE")) return null;
            long t = now.getAsLong();
            Store.run(c, "UPDATE of_grant SET state = 'REVOKED', updated_at = ? WHERE id = ?", t, grantId);
            Store.run(c, "DELETE FROM of_token WHERE grant_id = ?", grantId);
            Store.run(c, "UPDATE of_mandate SET state = 'ENDING' WHERE grant_id = ? AND state = 'LIVE'", grantId);
            Store.run(c, "UPDATE of_service SET state = 'REFUSED', hold_until = NULL WHERE grant_id = ? AND state = 'HELD'", grantId);
            Store.audit(c, g, actor, "revoke", grantId, "REVOKED", t);
            return null;
        });
        endOnRail();
    }

    /** Tells the rail about every mandate that ended here. */
    public void endOnRail() {
        for (String m : store.ending()) {
            try {
                rail.revoke(m);
                store.ended(m);
            } catch (A2AMandateRail.NotFound e) {
                store.ended(m);
            } catch (RuntimeException e) {
                org.jboss.logging.Logger.getLogger(Grants.class).warnf("rail not told yet that %s ended: %s", m, e.getMessage());
            }
        }
    }
}
