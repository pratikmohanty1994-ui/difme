package dev.difme.aa.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.aa.ports.Ports;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import dev.difme.vc.schema.Schemas;
import dev.difme.vc.store.Db;
import dev.difme.vc.store.Ids;
import java.net.URI;
import java.security.PublicKey;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.function.LongSupplier;

/**
 * The register of agent classes. A class is its manifest's hash; it may act for an institution only while that institution's
 * countersignature and a conformance certificate stand, and both are read again before every action.
 */
public final class Classes {
    static final String MANIFEST = Schemas.BASE + "difme.aa.agent-class.v1.json", ACTS = "internal_action";
    /** Consents one certificate request may name; the suite has five scenarios. */
    private static final int MAX_TRIALS = 8;
    private static final String HASH = "[A-Za-z0-9_-]{43}";
    private final Db db;
    private final Schemas schemas;
    private final Ports.Keys keys;
    private final String issuer;
    private final LongSupplier now;

    public Classes(Db db, Schemas schemas, Ports.Keys keys, String issuer, LongSupplier now) {
        this.db = db;
        this.schemas = schemas;
        this.keys = keys;
        this.issuer = issuer;
        this.now = now;
    }

    record Agents(String hash, String operator, JsonNode manifest) {
        String name() { return manifest.path("class").asText(); }
    }

    record Server(String url, String imageDigest, JsonNode tools) {
        /** The tool's side effect, or null when the server does not have it. */
        String effect(String tool) {
            JsonNode e = tools.path(tool);
            return e.isTextual() ? e.asText() : null;
        }
    }

    /** An MCP server the enclave may reach, set by its operators. {@code tools}: name to {@code read_only} or {@code internal_action}. */
    public void server(String id, JsonNode b) {
        String url = b.path("url").asText(), image = b.path("image_digest").asText();
        if (!id.matches(Parties.ID)) throw new Refused(400, "id: a lower-case name of 2 to 48 characters");
        try {
            URI u = URI.create(url);
            if (url.length() > 300 || u.getHost() == null || !"http".equals(u.getScheme()) && !"https".equals(u.getScheme())) throw new IllegalArgumentException();
        } catch (IllegalArgumentException e) {
            throw new Refused(400, "url: an http or https address");
        }
        if (!image.matches("sha256:[0-9a-f]{64}")) throw new Refused(400, "image_digest: sha256:<64 hex>");
        JsonNode tools = b.path("tools");
        if (!tools.isObject() || tools.isEmpty()) throw new Refused(400, "tools: at least one");
        tools.fields().forEachRemaining(t -> {
            if (!t.getKey().matches("[a-z][a-z0-9_.]{1,47}") || !t.getValue().asText().matches("read_only|internal_action")) throw new Refused(400, "tools: name to read_only or internal_action");
        });
        Object[] v = {url, image, tools.toString(), id};
        db.tx(c -> Sql.run(c, "UPDATE aa_server SET url = ?, image_digest = ?, tools = ? WHERE id = ?", v) > 0 ? 1
                : Sql.run(c, "INSERT INTO aa_server (url, image_digest, tools, id) VALUES (?,?,?,?)", v));
    }

    static Server server(Connection c, String id) throws SQLException {
        return Sql.one(c, r -> new Server(r.getString(1), r.getString(2), Sql.json(r.getString(3))), "SELECT url, image_digest, tools FROM aa_server WHERE id = ?", id);
    }

    public ObjectNode register(Parties.Call call) {
        JsonNode m = call.body().path("manifest");
        var wrong = schemas.validate(MANIFEST, m);
        if (!wrong.isEmpty()) throw new Refused(422, "manifest: " + wrong.get(0));
        if (!m.path("operator").asText().equals(call.party().id())) throw new Refused(403, "manifest: only its operator registers it");
        if (m.path("shape").asText().equals("service_provider") && Sql.has(m.path("institutions"), call.party().id()))
            throw new Refused(422, "manifest: a service provider is not the institution it serves");
        String hash = Sql.digest(m);
        db.tx(c -> {
            for (JsonNode i : m.path("institutions")) {
                Parties.Party p = Parties.find(c, i.asText());
                if (p == null || p.role() != Parties.Role.INSTITUTION) throw new Refused(422, "manifest: " + i.asText() + " is not a registered institution");
            }
            for (JsonNode t : m.path("tools")) {
                Server s = server(c, t.path("server").asText());
                if (s == null || !s.imageDigest().equals(t.path("image_digest").asText())) throw new Refused(422, "manifest: tool server " + t.path("server").asText() + " is not registered with this image");
                for (JsonNode n : t.path("names")) {
                    String effect = s.effect(n.asText());
                    if (effect == null) throw new Refused(422, "manifest: " + n.asText() + " is not a tool of " + t.path("server").asText());
                    if (effect.equals(ACTS) && !m.path("side_effects").asText().equals(ACTS)) throw new Refused(422, "manifest: a derive_only class cannot name " + n.asText() + ", which acts");
                }
            }
            return Sql.run(c, "INSERT INTO aa_class (hash, class, operator, manifest, jws, at) VALUES (?,?,?,?,?,?) ON CONFLICT DO NOTHING",
                    hash, m.path("class").asText(), call.party().id(), m.toString(), call.jws(), now.getAsLong());
        });
        return show(hash);
    }

    static Agents find(Connection c, String hash) throws SQLException {
        return hash.matches(HASH) ? Sql.one(c, r -> new Agents(r.getString(1), r.getString(2), Sql.json(r.getString(3))),
                "SELECT hash, operator, manifest FROM aa_class WHERE hash = ?", hash) : null;
    }

    private static Agents need(Connection c, String hash) throws SQLException {
        Agents a = find(c, hash);
        if (a == null) throw new Refused(404, "no such agent class");
        return a;
    }

    private static boolean live(JsonNode body, String hash) {
        if (!hash.equals(body.path("manifest_hash").asText())) throw new Refused(422, "manifest_hash: not the manifest this is for");
        if (!body.path("live").isBoolean()) throw new Refused(400, "live: true to stand behind the class, false to withdraw");
        return body.path("live").asBoolean();
    }

    /** An institution stands behind the class for its own data, or withdraws. */
    public ObjectNode countersign(String hash, Parties.Call call) {
        boolean live = live(call.body(), hash);
        db.tx(c -> {
            if (!Sql.has(need(c, hash).manifest().path("institutions"), call.party().id())) throw new Refused(403, "this class does not serve you");
            Object[] v = {live, call.jws(), now.getAsLong(), hash, call.party().id()};
            return Sql.run(c, "UPDATE aa_countersign SET live = ?, jws = ?, at = ? WHERE hash = ? AND institution = ?", v) > 0 ? 1
                    : Sql.run(c, "INSERT INTO aa_countersign (live, jws, at, hash, institution) VALUES (?,?,?,?,?)", v);
        });
        return show(hash);
    }

    /**
     * What the certifier does with a class. {@code trial}: names the consents, of its own made-up customers, on which the class
     * may work without a certificate, so that the conformance suite can be run. {@code live} true with {@code suite} and
     * {@code level}, the hardest side effect it covered: the certificate, which needs the verifier's receipt as {@code evidence}
     * wherever this enclave knows a verifier. {@code live} false: withdrawn, trials included.
     */
    public ObjectNode certify(String hash, Parties.Call call) {
        JsonNode b = call.body(), trial = b.path("trial");
        if (trial.isArray()) return trial(hash, trial, call);
        boolean live = live(b, hash);
        String suite = b.path("suite").asText(), level = b.path("level").asText();
        if (!suite.matches("[a-z0-9][a-z0-9./-]{2,39}")) throw new Refused(400, "suite: its name and version");
        if (!level.matches("derive_only|internal_action")) throw new Refused(400, "level: derive_only or internal_action");
        PublicKey verifier = live ? keys.verifier() : null;
        db.tx(c -> {
            Agents a = need(c, hash);
            if (verifier != null) {
                for (String handle : Conformance.tried(b.path("evidence"), suite, level, hash, a.manifest(), issuer, keys.signingKey(), verifier))
                    if (!call.party().id().equals(trier(c, hash, handle))) throw new Refused(422, "evidence: " + handle + " is not a trial of yours");
            }
            if (!live) Sql.run(c, "DELETE FROM aa_trial WHERE hash = ?", hash);
            Object[] v = {suite, level, live, call.jws(), now.getAsLong(), hash};
            return Sql.run(c, "UPDATE aa_certificate SET suite = ?, level = ?, live = ?, jws = ?, at = ? WHERE hash = ?", v) > 0 ? 1
                    : Sql.run(c, "INSERT INTO aa_certificate (suite, level, live, jws, at, hash) VALUES (?,?,?,?,?,?)", v);
        });
        return show(hash);
    }

    private ObjectNode trial(String hash, JsonNode handles, Parties.Call call) {
        if (!hash.equals(call.body().path("manifest_hash").asText())) throw new Refused(422, "manifest_hash: not the manifest this is for");
        if (handles.isEmpty() || handles.size() > MAX_TRIALS) throw new Refused(400, "trial: 1 to " + MAX_TRIALS + " consent handles");
        for (JsonNode h : handles) if (!h.asText().matches(Ids.UUID7)) throw new Refused(400, "trial: consent handles");
        db.tx(c -> {
            need(c, hash);
            for (JsonNode h : handles) {
                String body = Sql.one(c, r -> r.getString(1), "SELECT body FROM aa_consent WHERE handle = ? AND state = 'ACTIVE'", h.asText());
                if (body == null) throw new Refused(422, "trial: " + h.asText() + " is not a consent in force");
                Sql.run(c, "INSERT INTO aa_trial (hash, handle, certifier, at) VALUES (?,?,?,?) ON CONFLICT DO NOTHING", hash, h.asText(), call.party().id(), now.getAsLong());
                if (!call.party().id().equals(trier(c, hash, h.asText()))) throw new Refused(409, "trial: " + h.asText() + " is another certifier's");
            }
            return null;
        });
        return show(hash);
    }

    /** The certifier who tries the class on this consent, or null. */
    private static String trier(Connection c, String hash, String handle) throws SQLException {
        return Sql.one(c, r -> r.getString(1), "SELECT certifier FROM aa_trial WHERE hash = ? AND handle = ?", hash, handle);
    }

    /** Whether {@code certifier} tries some class on this consent, and so may read its receipts. */
    static boolean tries(Connection c, String certifier, String handle) throws SQLException {
        return Sql.one(c, r -> r.getInt(1), "SELECT 1 FROM aa_trial WHERE handle = ? AND certifier = ? LIMIT 1", handle, certifier) != null;
    }

    /** Why {@code a} may not act for {@code institution} under the consent {@code handle} now; null when it may. */
    static String standing(Connection c, Agents a, String institution, String handle) throws SQLException {
        Boolean signed = Sql.one(c, r -> r.getBoolean(1), "SELECT live FROM aa_countersign WHERE hash = ? AND institution = ?", a.hash(), institution);
        if (signed == null || !signed) return "not_countersigned";
        if (trier(c, a.hash(), handle) != null) return null;
        String level = Sql.one(c, r -> r.getString(1), "SELECT level FROM aa_certificate WHERE hash = ? AND live", a.hash());
        if (level == null) return "not_certified";
        return a.manifest().path("side_effects").asText().equals(ACTS) && !level.equals(ACTS) ? "not_certified" : null;
    }

    /**
     * The class with its standing, and the same as a verifiable credential (SD-JWT VC without hidden claims) signed by the
     * enclave. It is written afresh for each reader and lasts a day, so a withdrawal cannot be hidden behind an old one for longer.
     */
    public ObjectNode show(String hash) {
        ObjectNode o = db.tx(c -> {
            Agents a = need(c, hash);
            ObjectNode n = Jwk.JSON.createObjectNode().put("manifest_hash", hash);
            n.set("manifest", a.manifest());
            ArrayNode by = n.putArray("countersigned_by");
            Sql.all(c, r -> by.add(r.getString(1)), "SELECT institution FROM aa_countersign WHERE hash = ? AND live ORDER BY institution", hash);
            ObjectNode cert = Sql.one(c, r -> Jwk.JSON.createObjectNode().put("suite", r.getString(1)).put("level", r.getString(2)).put("status", r.getBoolean(3) ? "certified" : "withdrawn")
                    .put("at", r.getLong(4)), "SELECT suite, level, live, at FROM aa_certificate WHERE hash = ?", hash);
            n.set("certification", cert != null ? cert : Jwk.JSON.createObjectNode().put("status", "uncertified"));
            return n;
        });
        long t = now.getAsLong();
        ObjectNode claims = Jwk.JSON.createObjectNode().put("iss", issuer).put("vct", "https://schemas.difme.local/vct/agent-class/v1").put("iat", t).put("exp", t + 86_400);
        claims.setAll(o);
        o.put("credential", Jws.sign(Jwk.JSON.createObjectNode().put("typ", "dc+sd-jwt"), claims, keys.signer()) + "~");
        return o;
    }
}
