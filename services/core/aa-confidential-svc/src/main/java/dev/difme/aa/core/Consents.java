package dev.difme.aa.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.aa.ports.Ports;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Jwe;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.schema.Schemas;
import dev.difme.vc.store.Db;
import dev.difme.vc.store.Ids;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/** Consents and the data under them: from the customer's confirmation to the receipt of its deletion. */
public final class Consents {
    static final String CONSENT = Schemas.BASE + "difme.aa.consent.processing.v1.json", DATASET = Schemas.BASE + "difme.aa.dataset.v1.json";
    static final String ACTIVE = "ACTIVE", REVOKED = "REVOKED", EXPIRED = "EXPIRED";
    private static final Map<String, Long> UNIT = Map.of("HOUR", 3_600L, "DAY", 86_400L, "MONTH", 30 * 86_400L, "YEAR", 365 * 86_400L);
    private final Db db;
    private final Schemas schemas;
    private final Ports.Keys keys;
    private final Ports.Surface surface;
    private final Receipts receipts;
    private final LongSupplier now;

    public Consents(Db db, Schemas schemas, Ports.Keys keys, Ports.Surface surface, Receipts receipts, LongSupplier now) {
        this.db = db;
        this.schemas = schemas;
        this.keys = keys;
        this.surface = surface;
        this.receipts = receipts;
        this.now = now;
    }

    record Consent(String handle, String aa, String provider, String institution, JsonNode body, String state, long exp) {
        boolean active() { return state.equals(ACTIVE); }
        JsonNode processing() { return body.path("processing"); }
    }

    record Delivery(String id, String digest, String jwe, long deleteAt) {}

    /** The consent, locked until the transaction ends. One whose time is up is ended here first, so no caller ever acts on it. */
    Consent lock(Connection c, String handle) throws SQLException {
        Consent k = !handle.matches(Ids.UUID7) ? null : Sql.one(c, r -> new Consent(r.getString(1), r.getString(2), r.getString(3), r.getString(4), Sql.json(r.getString(5)), r.getString(6), r.getLong(7)),
                "SELECT handle, aa, provider, institution, body, state, exp FROM aa_consent WHERE handle = ? FOR UPDATE", handle);
        if (k == null) throw new Refused(404, "no such consent");
        return k.active() && now.getAsLong() >= k.exp() ? end(c, k, EXPIRED) : k;
    }

    // ---- the account aggregator ----

    /** Registers a consent the customer confirmed, as a whole and with their own key, on the trusted surface. */
    public ObjectNode grant(Parties.Call call) {
        JsonNode k = call.body().path("consent"), yes = call.body().path("confirmation");
        var wrong = schemas.validate(CONSENT, k);
        if (!wrong.isEmpty()) throw new Refused(422, "consent: " + wrong.get(0));
        if (!k.path("aa").asText().equals(call.party().id())) throw new Refused(403, "consent: issued by another account aggregator");
        long t = now.getAsLong(), life = k.path("data_life_seconds").asLong(), exp = k.path("expires_at").asLong();
        if (exp <= t || exp <= k.path("issued_at").asLong()) throw new Refused(422, "consent: already over");
        if (date(k.path("data_range").path("from")).isAfter(date(k.path("data_range").path("to")))) throw new Refused(422, "consent: data_range ends before it begins");
        JsonNode p = k.path("processing");
        for (JsonNode o : p.path("retained_outputs")) {
            if (o.path("ttl_seconds").asLong() > life) throw new Refused(422, "consent: " + o.path("output").asText() + " cannot be kept longer than the data it comes from");
            if (!Sql.has(p.path("kinds"), o.path("output").asText())) throw new Refused(422, "consent: " + o.path("output").asText() + " is kept but not allowed");
        }
        String handle = k.path("consent_handle").asText(), digest = Sql.digest(k);
        db.tx(c -> {
            party(c, k, "provider", Parties.Role.PROVIDER);
            party(c, k, "institution", Parties.Role.INSTITUTION);
            if (Sql.one(c, r -> r.getInt(1), "SELECT seq FROM aa_consent WHERE handle = ?", handle) != null) throw new Refused(409, "consent: this handle is taken");
            return null;
        });
        String event = yes.path("event_jws").asText(null), eat = yes.path("device_eat").asText(null);
        if (!yes.path("holder_jwk").isObject() || event == null || eat == null) throw new Refused(400, "confirmation: holder_jwk, event_jws and device_eat are required");
        String jkt = surface.confirm("consent", handle, digest, yes.path("holder_jwk"), event, eat);
        int made = db.tx(c -> Sql.run(c, "INSERT INTO aa_consent (handle, aa, provider, institution, body, jws, digest, holder_jkt, state, at, exp, seq) VALUES (?,?,?,?,?,?,?,?,?,?,?,0) ON CONFLICT DO NOTHING",
                handle, call.party().id(), k.path("provider").asText(), k.path("institution").asText(), k.toString(), call.jws(), digest, jkt, ACTIVE, t, exp));
        if (made == 0) throw new Refused(409, "consent: this handle is taken");
        return Jwk.JSON.createObjectNode().put("consent_handle", handle).put("state", ACTIVE).put("digest", digest);
    }

    private static void party(Connection c, JsonNode consent, String field, Parties.Role role) throws SQLException {
        Parties.Party p = Parties.find(c, consent.path(field).asText());
        if (p == null || p.role() != role) throw new Refused(422, "consent: " + field + " is not registered as one");
    }

    private static LocalDate date(JsonNode n) {
        try {
            return LocalDate.parse(n.asText());
        } catch (java.time.DateTimeException e) {
            throw new Refused(422, "no such date: " + n.asText());
        }
    }

    /** Ends the consent. Whatever holds the lock after this sees it ended: no later action can begin. */
    public ObjectNode revoke(String handle, Parties.Call call) {
        return db.tx(c -> {
            Consent k = mine(c, handle, call.party());
            if (k.active()) k = end(c, k, REVOKED);
            return Jwk.JSON.createObjectNode().put("consent_handle", handle).put("state", k.state());
        });
    }

    private Consent mine(Connection c, String handle, Parties.Party aa) throws SQLException {
        Consent k = lock(c, handle);
        if (!k.aa().equals(aa.id())) throw new Refused(404, "no such consent");
        return k;
    }

    private Consent end(Connection c, Consent k, String state) throws SQLException {
        Sql.run(c, "UPDATE aa_consent SET state = ?, ended_at = ? WHERE handle = ?", state, now.getAsLong(), k.handle());
        String reason = state.equals(EXPIRED) ? "consent_expired" : "consent_revoked";
        if (state.equals(EXPIRED)) receipts.add(c, k.handle(), "ExpiryReceipt", Jwk.JSON.createObjectNode());
        for (Runs.Run r : Runs.open(c, k.handle())) receipts.add(c, k.handle(), "TerminationReceipt", r.facts().put("reason", reason));
        Sql.run(c, "UPDATE aa_run SET state = 'TERMINATED' WHERE handle = ? AND state = 'OPEN'", k.handle());
        for (Delivery d : deliveries(c, k.handle())) forget(c, k.handle(), d, reason);
        // an expired consent allows nothing new, but what it let the institution keep has its own time, never longer than the data's
        if (state.equals(REVOKED)) for (Kept o : kept(c, k.handle())) forget(c, k.handle(), o, reason);
        return new Consent(k.handle(), k.aa(), k.provider(), k.institution(), k.body(), state, k.exp());
    }

    // ---- the provider's data ----

    private static List<Delivery> deliveries(Connection c, String handle) throws SQLException {
        return Sql.all(c, r -> new Delivery(r.getString(1), r.getString(2), r.getString(3), r.getLong(4)),
                "SELECT id, digest, jwe, delete_at FROM aa_delivery WHERE handle = ? AND jwe IS NOT NULL ORDER BY at, id", handle);
    }

    /** The newest data still allowed to exist, or null. */
    Delivery latest(Connection c, String handle) throws SQLException {
        List<Delivery> l = deliveries(c, handle);
        return l.isEmpty() || l.get(l.size() - 1).deleteAt() <= now.getAsLong() ? null : l.get(l.size() - 1);
    }

    /** Decrypted inside the enclave, for one use; null when it is not what the provider's digest says. */
    JsonNode read(Delivery d) {
        byte[] plain;
        try {
            plain = Jwe.open(d.jwe(), keys.dataKid(), keys::unwrap);
        } catch (IllegalArgumentException e) {
            return null;
        }
        return B64.enc(B64.sha256(plain)).equals(d.digest()) ? tree(plain) : null;
    }

    private static JsonNode tree(byte[] b) {
        try {
            return Jwk.JSON.readTree(b);
        } catch (java.io.IOException e) {
            return null;
        }
    }

    public ObjectNode deliver(String handle, Parties.Call call) {
        String jwe = call.body().path("dataset").asText(), digest = call.body().path("dataset_digest").asText();
        if (!digest.matches("[A-Za-z0-9_-]{43}")) throw new Refused(400, "dataset_digest: base64url SHA-256");
        JsonNode data = read(new Delivery("", digest, jwe, 0));
        if (data == null) throw new Refused(422, "dataset: does not open with the enclave key, or is not what dataset_digest says");
        var wrong = schemas.validate(DATASET, data);
        if (!wrong.isEmpty()) throw new Refused(422, "dataset: not in the form agreed"); // the validator's message could quote the data
        String id = Ids.uuid7();
        long t = now.getAsLong();
        // a consent that ran out is ended by lock(): that has to be committed, so the refusal comes after the transaction
        ObjectNode done = db.tx(c -> {
            Consent k = lock(c, handle);
            if (!k.provider().equals(call.party().id())) throw new Refused(404, "no such consent");
            if (!k.active()) return null;
            within(k.body(), data);
            JsonNode f = k.body().path("frequency");
            int had = Sql.one(c, r -> r.getInt(1), "SELECT COUNT(*) FROM aa_delivery WHERE handle = ? AND at > ?", handle, t - UNIT.get(f.path("unit").asText()));
            if (had >= f.path("value").asInt()) throw new Refused(429, "the consent allows no more deliveries for now");
            Sql.run(c, "INSERT INTO aa_delivery (id, handle, digest, jwe, at, delete_at) VALUES (?,?,?,?,?,?)", id, handle, digest, jwe, t, t + k.body().path("data_life_seconds").asLong());
            return answer(receipts.add(c, handle, "DeliveryReceipt", Jwk.JSON.createObjectNode().put("provider", k.provider()).put("dataset_digest", digest)));
        });
        if (done == null) throw new Refused(403, "the consent is over");
        return done;
    }

    private static ObjectNode answer(Receipts.Receipt r) { return Jwk.JSON.createObjectNode().put("receipt", r.jws()); }

    /** The data holds nothing the consent does not name. */
    private static void within(JsonNode consent, JsonNode data) {
        JsonNode scopes = consent.path("data_scopes");
        if (data.has("balance") && !Sql.has(scopes, "deposit.balance") || !data.path("transactions").isEmpty() && !Sql.has(scopes, "deposit.transactions"))
            throw new Refused(422, "dataset: more than the consent's data_scopes");
        LocalDate from = date(consent.path("data_range").path("from")), to = date(consent.path("data_range").path("to"));
        for (JsonNode x : data.path("transactions")) {
            LocalDate d = date(x.path("date"));
            if (d.isBefore(from) || d.isAfter(to)) throw new Refused(422, "dataset: a transaction outside the consent's data_range");
        }
    }

    // ---- what the institution may keep ----

    record Kept(String id, String output, String jwe, long deleteAt) {}

    private static List<Kept> kept(Connection c, String handle) throws SQLException {
        return Sql.all(c, r -> new Kept(r.getString(1), r.getString(2), r.getString(3), r.getLong(4)), "SELECT id, output, jwe, delete_at FROM aa_retained WHERE handle = ? ORDER BY at, id", handle);
    }

    /** Keeps {@code output} for the institution, encrypted to its key, when the consent says so. Returns until when, or 0. */
    long keep(Connection c, Consent k, String run, String kind, ObjectNode output, Delivery from) throws SQLException {
        for (JsonNode o : k.processing().path("retained_outputs")) {
            if (!o.path("output").asText().equals(kind)) continue;
            long t = now.getAsLong(), until = Math.min(t + o.path("ttl_seconds").asLong(), from.deleteAt());
            String jwe = Jwe.seal(output.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8), Jwk.toKey(Parties.find(c, k.institution()).encJwk()), k.institution());
            Sql.run(c, "INSERT INTO aa_retained (id, handle, run, output, jwe, at, delete_at) VALUES (?,?,?,?,?,?,?)", Ids.uuid7(), k.handle(), run, kind, jwe, t, until);
            return until;
        }
        return 0;
    }

    public ObjectNode retained(String handle, Parties.Call call) {
        return db.tx(c -> {
            Consent k = lock(c, handle);
            if (!k.institution().equals(call.party().id())) throw new Refused(404, "no such consent");
            ObjectNode o = Jwk.JSON.createObjectNode().put("consent_handle", handle).put("state", k.state());
            ArrayNode l = o.putArray("outputs");
            for (Kept x : kept(c, handle)) if (x.deleteAt() > now.getAsLong()) l.addObject().put("output", x.output()).put("jwe", x.jwe()).put("delete_at", x.deleteAt());
            return o;
        });
    }

    // ---- deletion ----

    private void forget(Connection c, String handle, Delivery d, String reason) throws SQLException {
        Sql.run(c, "UPDATE aa_delivery SET jwe = NULL WHERE id = ?", d.id());
        receipts.add(c, handle, "DeletionReceipt", Jwk.JSON.createObjectNode().put("deleted", "data").put("dataset_digest", d.digest()).put("reason", reason));
    }

    private void forget(Connection c, String handle, Kept o, String reason) throws SQLException {
        Sql.run(c, "DELETE FROM aa_retained WHERE id = ?", o.id());
        receipts.add(c, handle, "DeletionReceipt", Jwk.JSON.createObjectNode().put("deleted", "output").put("output", o.output()).put("reason", reason));
    }

    /** Ends consents whose time is up and deletes what may no longer exist. */
    public void sweep() {
        long t = now.getAsLong();
        List<String> due = db.tx(c -> Sql.all(c, r -> r.getString(1), "SELECT handle FROM aa_consent WHERE state = 'ACTIVE' AND exp <= ? UNION SELECT handle FROM aa_delivery WHERE jwe IS NOT NULL AND delete_at <= ? "
                + "UNION SELECT handle FROM aa_retained WHERE delete_at <= ?", t, t, t));
        for (String h : due) db.tx(c -> {
            lock(c, h);
            for (Delivery d : deliveries(c, h)) if (d.deleteAt() <= t) forget(c, h, d, "data_life_over");
            for (Kept o : kept(c, h)) if (o.deleteAt() <= t) forget(c, h, o, "retention_over");
            return null;
        });
    }

    // ---- the customer's receipt ----

    /** The chain and what it says in plain words, for the account aggregator that issued the consent and nobody else. */
    public ObjectNode receipts(String handle, Parties.Call call) {
        return db.tx(c -> {
            boolean trial = call.party().role() == Parties.Role.CERTIFIER;
            if (trial && !Classes.tries(c, call.party().id(), handle)) throw new Refused(404, "no such consent");
            Consent k = trial ? lock(c, handle) : mine(c, handle, call.party());
            List<String> chain = Receipts.chain(c, handle);
            String head = receipts.head(handle, chain);
            List<JsonNode> all;
            try {
                all = Receipts.verify(chain, head, keys.signingKey());
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("receipt chain of " + handle + ": " + e.getMessage()); // someone changed the table: nothing is released
            }
            Map<String, String> names = new HashMap<>();
            for (JsonNode r : all) for (String f : new String[] {"class", "child_class"}) if (r.has(f) && !names.containsKey(r.path(f).asText())) {
                String n = r.path(f).asText();
                names.put(n, Sql.one(c, x -> Sql.json(x.getString(1)).path("name").asText(n), "SELECT manifest FROM aa_class WHERE class = ? ORDER BY at DESC LIMIT 1", n));
            }
            ObjectNode o = Jwk.JSON.createObjectNode().put("consent_handle", handle).put("state", k.state()).put("simulated_tee", true);
            o.put("summary", Plain.summary(k, Parties.find(c, k.provider()).name(), Parties.find(c, k.institution()).name()));
            ArrayNode lines = o.putArray("lines");
            for (JsonNode r : all) lines.addObject().put("at", r.path("at").asLong()).put("text", Plain.line(r, names, Parties.find(c, k.provider()).name()));
            ArrayNode l = o.putArray("chain");
            chain.forEach(l::add);
            return o.put("head", head);
        });
    }
}
