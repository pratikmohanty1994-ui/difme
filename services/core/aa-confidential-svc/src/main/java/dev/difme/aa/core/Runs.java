package dev.difme.aa.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.aa.ports.Ports;
import dev.difme.vc.AadhaarGuard;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.store.Db;
import dev.difme.vc.store.Ids;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * Agents at work. An agent never holds the data: it asks for a kind of processing, which runs in here, or for a tool,
 * which is called from in here. Before each action the consent, the class and the scope are checked again under the lock
 * on the consent, so nothing begins after a revocation. Whatever happens leaves a receipt, a refusal included.
 */
public final class Runs {
    private static final int DEPTH = 3, ARGUMENTS = 8 * 1024;
    private final Db db;
    private final Consents consents;
    private final Receipts receipts;
    private final Ports.Tools tools;
    private final long actionSeconds;
    private final LongSupplier now;

    public Runs(Db db, Consents consents, Receipts receipts, Ports.Tools tools, long actionSeconds, LongSupplier now) {
        this.db = db;
        this.consents = consents;
        this.receipts = receipts;
        this.tools = tools;
        this.actionSeconds = actionSeconds;
        this.now = now;
    }

    /** {@code scope}: the kinds and side effect left after the consent, the class and every parent had their say. */
    record Run(String id, String handle, Classes.Agents agents, String parent, String spawnedBy, int depth, JsonNode scope, String delivery, String readReceipt, String state) {
        /** What every receipt about this run says. */
        ObjectNode facts() {
            ObjectNode o = Jwk.JSON.createObjectNode().put("run", id).put("class", agents.name()).put("manifest_hash", agents.hash());
            if (readReceipt != null) o.put("read", readReceipt);
            if (spawnedBy != null) o.put("spawned_by", spawnedBy);
            return o;
        }
    }

    private static final String COLUMNS = "r.id, r.handle, r.hash, r.parent, r.spawned_by, r.depth, r.scope, r.delivery, r.read_receipt, r.state, a.operator, a.manifest FROM aa_run r JOIN aa_class a ON a.hash = r.hash ";

    private static Run row(java.sql.ResultSet r) throws SQLException {
        return new Run(r.getString(1), r.getString(2), new Classes.Agents(r.getString(3), r.getString(11), Sql.json(r.getString(12))), r.getString(4), r.getString(5), r.getInt(6),
                Sql.json(r.getString(7)), r.getString(8), r.getString(9), r.getString(10));
    }

    static List<Run> open(Connection c, String handle) throws SQLException {
        return Sql.all(c, Runs::row, "SELECT " + COLUMNS + "WHERE r.handle = ? AND r.state = 'OPEN' ORDER BY r.id", handle);
    }

    private static Run find(Connection c, String id) throws SQLException {
        Run r = id.matches(Ids.UUID7) ? Sql.one(c, Runs::row, "SELECT " + COLUMNS + "WHERE r.id = ?", id) : null;
        if (r == null) throw new Refused(404, "no such run");
        return r;
    }

    /** What a transaction came to. A refusal is a result, not an exception, because its receipt has to be committed. */
    private record Outcome(ObjectNode answer, String refused, String receipt) {
        ObjectNode get() {
            if (refused != null) throw new Refused(403, "refused: " + refused.replace('_', ' '), receipt);
            return answer;
        }
    }

    private Outcome refuse(Connection c, String handle, ObjectNode facts, String reason) throws SQLException {
        return new Outcome(null, reason, receipts.add(c, handle, "RefusalReceipt", facts.put("reason", reason)).jws());
    }

    // ---- starting ----

    /** Starts a run of a class under a consent, or, with {@code parent_run}, lets a running agent bring in another. */
    public ObjectNode start(String handle, Parties.Call call) {
        String hash = call.body().path("manifest_hash").asText(), parentId = call.body().path("parent_run").asText(null), id = Ids.uuid7();
        return db.tx(c -> {
            Consents.Consent k = consents.lock(c, handle);
            Classes.Agents a = Classes.find(c, hash);
            Run parent = parentId == null ? null : find(c, parentId);
            if (parent != null && !parent.handle().equals(handle)) throw new Refused(404, "no such run");
            // a class is started by its operator, a child by the operator of the agent that brings it in
            if (a == null || !call.party().id().equals(parent == null ? a.operator() : parent.agents().operator())) throw new Refused(404, "no such agent class of yours");
            ObjectNode facts = Jwk.JSON.createObjectNode().put("class", a.name()).put("manifest_hash", hash);
            if (parent != null) {
                facts.put("run", parent.id()).put("action", "spawn");
                if (parent.spawnedBy() != null) facts.put("spawned_by", parent.spawnedBy());
            }
            String no = over(k);
            if (no == null) no = allowed(c, k, a);
            if (no == null && parent != null) no = child(parent, a);
            if (no != null) return refuse(c, handle, facts, no);
            JsonNode scope = scope(k, a, parent);
            String spawn = null;
            if (parent != null) spawn = receipts.add(c, handle, "SystemReceipt", parent.facts().put("action", "spawn").put("child_run", id).put("child_class", a.name())).id();
            Sql.run(c, "INSERT INTO aa_run (id, handle, hash, parent, spawned_by, depth, scope, delivery, read_receipt, state, at) VALUES (?,?,?,?,?,?,?,?,?,'OPEN',?)", id, handle, hash, parentId, spawn,
                    parent == null ? 1 : parent.depth() + 1, scope.toString(), parent == null ? null : parent.delivery(), parent == null ? null : parent.readReceipt(), now.getAsLong());
            ObjectNode o = Jwk.JSON.createObjectNode().put("run", id).put("class", a.name());
            o.set("scope", scope);
            return new Outcome(o, null, null);
        }).get();
    }

    private static String over(Consents.Consent k) {
        return k.active() ? null : k.state().equals(Consents.EXPIRED) ? "consent_expired" : "consent_revoked";
    }

    /** Why the class may not work under the consent at this moment, or null. */
    private static String allowed(Connection c, Consents.Consent k, Classes.Agents a) throws SQLException {
        if (!k.processing().isObject()) return "no_processing_allowed";
        for (JsonNode x : k.processing().path("agent_classes"))
            if (x.path("class").asText().equals(a.name()) && x.path("manifest_hash").asText().equals(a.hash())) return Classes.standing(c, a, k.institution(), k.handle());
        return "class_not_in_consent";
    }

    private static String child(Run parent, Classes.Agents a) {
        if (!parent.state().equals("OPEN")) return "run_closed";
        if (!Sql.has(parent.agents().manifest().path("permitted_children"), a.name())) return "child_not_permitted";
        return parent.depth() >= DEPTH ? "too_deep" : null;
    }

    private static JsonNode scope(Consents.Consent k, Classes.Agents a, Run parent) {
        JsonNode p = k.processing(), m = a.manifest();
        ObjectNode o = Jwk.JSON.createObjectNode();
        var kinds = o.putArray("kinds");
        for (JsonNode n : p.path("kinds")) {
            Derive.Kind kind = Derive.KINDS.get(n.asText());
            boolean may = Sql.has(m.path("kinds"), n.asText()) && (parent == null || Sql.has(parent.scope().path("kinds"), n.asText()));
            for (String s : kind.scopes()) may &= Sql.has(k.body().path("data_scopes"), s) && Sql.has(m.path("data_scopes"), s);
            if (may) kinds.add(n.asText());
        }
        boolean acts = p.path("side_effects").asText().equals(Classes.ACTS) && m.path("side_effects").asText().equals(Classes.ACTS)
                && (parent == null || parent.scope().path("side_effects").asText().equals(Classes.ACTS));
        return o.put("side_effects", acts ? Classes.ACTS : "derive_only");
    }

    // ---- acting ----

    /** One action: {@code processing} names a kind, or {@code tool} a server, a tool and its arguments. */
    public ObjectNode act(String runId, Parties.Call call) {
        JsonNode kind = call.body().path("processing"), tool = call.body().path("tool");
        if (kind.isTextual() == tool.isObject()) throw new Refused(400, "either processing or tool");
        return kind.isTextual() ? process(runId, kind.asText(), call.party()) : use(runId, tool, call.party());
    }

    private Run mine(Connection c, String id, Parties.Party who) throws SQLException {
        Run r = find(c, id);
        if (!r.agents().operator().equals(who.id())) throw new Refused(404, "no such run");
        return r;
    }

    /** The checks before any action: the consent, then the run, then the class's standing now. */
    private static String before(Connection c, Consents.Consent k, Run r) throws SQLException {
        String no = over(k);
        if (no == null && !r.state().equals("OPEN")) no = "run_closed";
        return no != null ? no : allowed(c, k, r.agents());
    }

    /** The run as it is now, read under the consent's lock. */
    private record Held(Consents.Consent consent, Run run) {}

    private Held hold(Connection c, String runId, Parties.Party who) throws SQLException {
        Consents.Consent k = consents.lock(c, mine(c, runId, who).handle());
        return new Held(k, mine(c, runId, who));
    }

    private ObjectNode process(String runId, String kind, Parties.Party who) {
        return db.tx(c -> {
            Held h = hold(c, runId, who);
            Consents.Consent k = h.consent();
            Run r = h.run();
            Derive.Kind how = Derive.KINDS.get(kind);
            String no = before(c, k, r);
            if (no == null && (how == null || !Sql.has(r.scope().path("kinds"), kind))) no = "kind_not_allowed";
            if (no == null) for (String t : how.transforms()) if (Sql.has(k.processing().path("forbidden_transforms"), t)) no = "transform_forbidden";
            Consents.Delivery d = no == null ? consents.latest(c, k.handle()) : null;
            if (no == null && d == null) no = "no_data";
            JsonNode data = no == null ? consents.read(d) : null;
            if (no == null && data == null) no = "digest_mismatch";
            ObjectNode facts = r.facts();
            if (no != null) return refuse(c, k.handle(), facts.put("action", "process"), no);
            if (!d.id().equals(r.delivery())) { // this run's first sight of this data
                facts.remove("read");
                String read = receipts.add(c, k.handle(), "ReadReceipt", facts.deepCopy().put("dataset_digest", d.digest())).id();
                Sql.run(c, "UPDATE aa_run SET delivery = ?, read_receipt = ? WHERE id = ?", d.id(), read, r.id());
                facts.put("read", read);
            }
            ObjectNode out = how.of().apply(data);
            facts.put("action", "process").put("output", kind).put("output_digest", Sql.digest(out));
            long until = consents.keep(c, k, r.id(), kind, out, d);
            if (until > 0) facts.put("retained_until", until);
            return new Outcome(answer(receipts.add(c, k.handle(), "SystemReceipt", facts), out), null, null);
        }).get();
    }

    private static ObjectNode answer(Receipts.Receipt r, JsonNode output) {
        ObjectNode o = Jwk.JSON.createObjectNode();
        o.set("output", output);
        return o.put("receipt", r.jws());
    }

    /**
     * A tool call in two steps, because the lock is not held while another service answers. The call is written down first; when
     * its answer comes the consent is looked at again, and if it ended meanwhile the answer is thrown away.
     */
    private ObjectNode use(String runId, JsonNode asked, Parties.Party who) {
        String server = asked.path("server").asText(), name = asked.path("name").asText(), id = Ids.uuid7();
        if (!asked.path("arguments").isObject() || asked.path("arguments").toString().length() > ARGUMENTS) throw new Refused(400, "tool.arguments: an object of at most " + ARGUMENTS + " characters");
        ObjectNode arguments = (ObjectNode) asked.path("arguments");
        String[] url = new String[1];
        ObjectNode seen = Jwk.JSON.createObjectNode();
        db.tx(c -> {
            Held h = hold(c, runId, who);
            Consents.Consent k = h.consent();
            Run r = h.run();
            Classes.Server s = Classes.server(c, server);
            String effect = s == null ? null : s.effect(name), no = before(c, k, r);
            if (no == null && (effect == null || !named(r.agents().manifest(), server, s.imageDigest(), name))) no = "tool_not_in_manifest";
            if (no == null && Sql.has(k.processing().path("forbidden_transforms"), "share_with_tool")) no = "transform_forbidden";
            if (no == null && effect.equals(Classes.ACTS) && !r.scope().path("side_effects").asText().equals(Classes.ACTS)) no = "side_effect_not_allowed";
            if (no == null && r.readReceipt() == null) no = "nothing_read_yet";
            if (no == null && AadhaarGuard.matches(arguments)) no = "identity_number";
            if (no != null) return refuse(c, k.handle(), r.facts().put("action", "tool"), no);
            url[0] = s.url();
            seen.put("server", server).put("name", name).put("side_effect", effect).put("image_digest", s.imageDigest()).put("arguments_digest", Sql.digest(arguments));
            Sql.run(c, "INSERT INTO aa_call (id, run, handle, tool, done, at) VALUES (?,?,?,?,FALSE,?)", id, r.id(), k.handle(), seen.toString(), now.getAsLong());
            return new Outcome(null, null, null);
        }).get();
        JsonNode result = null;
        try {
            Ports.Answer a = tools.call(url[0], id, name, arguments);
            boolean leaks = AadhaarGuard.matches(a.result());
            if (!leaks) result = a.result();
            seen.put("result_digest", Sql.digest(a.result())).put("outcome", a.error() || leaks ? "error" : "answered");
        } catch (Ports.Unavailable e) {
            seen.put("outcome", "no_answer");
        }
        JsonNode got = result;
        Outcome o = finish(id, seen, got);
        if (o == null) throw new Refused(409, "the call took too long and was closed without its answer");
        ObjectNode answer = o.get();
        if (got == null) throw new Refused(502, "the tool gave no usable answer", answer.path("receipt").asText());
        return answer;
    }

    /** Whether the manifest names this tool on this server with the image registered now. */
    private static boolean named(JsonNode manifest, String server, String image, String tool) {
        for (JsonNode t : manifest.path("tools"))
            if (t.path("server").asText().equals(server) && t.path("image_digest").asText().equals(image) && Sql.has(t.path("names"), tool)) return true;
        return false;
    }

    /** Writes the receipt of a call once; null when it already has one. */
    private Outcome finish(String callId, ObjectNode seen, JsonNode result) {
        return db.tx(c -> {
            String[] at = Sql.one(c, r -> new String[] {r.getString(1), r.getString(2)}, "SELECT run, handle FROM aa_call WHERE id = ?", callId);
            Consents.Consent k = consents.lock(c, at[1]);
            if (Sql.run(c, "UPDATE aa_call SET done = TRUE WHERE id = ? AND NOT done", callId) == 0) return null;
            Run r = find(c, at[0]);
            ObjectNode facts = r.facts().put("action", "tool");
            facts.set("tool", seen);
            if (over(k) == null && r.state().equals("OPEN")) return new Outcome(answer(receipts.add(c, k.handle(), "SystemReceipt", facts), result), null, null);
            String why = over(k) == null ? "run_closed" : over(k);
            return new Outcome(null, why, receipts.add(c, k.handle(), "TerminationReceipt", facts.put("reason", why)).jws());
        });
    }

    // ---- ending ----

    /** The agent is done. Agents it brought in, and theirs, end with it. */
    public ObjectNode end(String runId, Parties.Call call) {
        return db.tx(c -> {
            Run r = hold(c, runId, call.party()).run();
            if (r.state().equals("OPEN")) close(c, r);
            return Jwk.JSON.createObjectNode().put("run", runId).put("state", find(c, runId).state());
        });
    }

    private static void close(Connection c, Run r) throws SQLException {
        Sql.run(c, "UPDATE aa_run SET state = 'ENDED' WHERE id = ?", r.id());
        for (Run x : open(c, r.handle())) if (r.id().equals(x.parent())) close(c, x);
    }

    /** Calls whose answer never came back here, after a crash for one: they were made, so they are written down. */
    public void sweep() {
        record Lost(String id, JsonNode tool) {}
        List<Lost> lost = db.tx(c -> Sql.all(c, r -> new Lost(r.getString(1), Sql.json(r.getString(2))), "SELECT id, tool FROM aa_call WHERE NOT done AND at <= ?", now.getAsLong() - actionSeconds));
        for (Lost l : lost) finish(l.id(), ((ObjectNode) l.tool()).put("outcome", "no_answer"), null);
    }
}
