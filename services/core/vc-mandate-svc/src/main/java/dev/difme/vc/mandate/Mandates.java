package dev.difme.vc.mandate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.delegation.DelegationChain;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Jcs;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import dev.difme.vc.schema.Schemas;
import dev.difme.vc.status.StatusList;
import dev.difme.vc.store.Db;
import dev.difme.vc.surface.SurfaceEvents;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

/**
 * Open and closed mandates (ADR-034 §3). An open mandate is the human's signed bounds, registered from the edge trusted
 * surface; a closed mandate is one concrete action an agent signs with the open mandate's {@code cnf} key (or a key
 * delegated from it). {@link #check} decides a closed mandate against the live state of its open mandate and, when it
 * is allowed, reserves its amount and consumes its nonce in the same transaction.
 */
public final class Mandates {
    static final ObjectMapper JSON = new ObjectMapper();
    public static final String OPEN = Schemas.BASE + "difme.mandate.open.v1.json";
    public static final String CLOSED = Schemas.BASE + "difme.mandate.closed.v1.json";
    static final String THUMB = "urn:ietf:params:oauth:jwk-thumbprint:sha-256:";

    public record Config(String platformDid, String statusBase, int statusListId, int statusListSize, long skewSeconds) {
        String statusUri() { return statusBase + "/status/" + statusListId; }
    }

    /** An HTTP problem (RFC 9457) the resource maps to its status. */
    public static final class Problem extends RuntimeException {
        public final int status;
        public Problem(int status, String title) {
            super(title);
            this.status = status;
        }
    }

    /** The live state of an open mandate, with the bounds a drafter needs (the spec compiler, ADR-038). */
    public record View(String mandate_id, String state, int status_idx, long spent_minor, long cap_minor, String esign_txn, String currency,
                       long max_order_minor, String action_schema, boolean needs_esign, long exp, String holder_jkt) {}

    public record Check(boolean allowed, List<String> reasons, Long remaining_minor) {}

    private final Db db;
    private final Schemas schemas;
    private final SurfaceEvents surface;
    private final LongSupplier now;
    private final Config cfg;

    private final ProductMatch products = ProductMatch.fromClasspath();
    /** Where purchases of one mandate wait for each other ({@link #inTurn}); two mandates may share a queue. */
    private final ReentrantLock[] turns = Stream.generate(() -> new ReentrantLock(true)).limit(64).toArray(ReentrantLock[]::new);

    public Mandates(Db db, Schemas schemas, SurfaceEvents surface, LongSupplier nowSeconds, Config cfg) {
        this.db = db;
        this.schemas = schemas;
        this.surface = surface;
        this.now = nowSeconds;
        this.cfg = cfg;
    }

    /** SHA-256 (base64url) of the JCS form: the open mandate digest, and the eSign InputHash in hex. */
    public static byte[] jcsHash(JsonNode n) {
        return B64.sha256(Jcs.canonicalize(n).getBytes(StandardCharsets.UTF_8));
    }

    // ---------------------------------------------------------------------------------------------------------- open

    public View register(String jws, String eventJws, String deviceEat) {
        Jws.Parsed parsed;
        try {
            parsed = Jws.parse(jws);
        } catch (IllegalArgumentException e) {
            throw new Problem(422, e.getMessage());
        }
        ObjectNode m = parsed.payload();
        List<String> errs = schemas.validate(OPEN, m);
        if (!errs.isEmpty()) throw new Problem(422, "open mandate: " + String.join("; ", errs.subList(0, Math.min(5, errs.size()))));
        JsonNode holder = m.path("principals").path("human").path("holder_jwk");
        try {
            Jws.verify(jws, Jwk.toKey(holder));
        } catch (IllegalArgumentException e) {
            throw new Problem(422, "open mandate: not signed by the holder key (" + e.getMessage() + ")");
        }
        String thumb = Jwk.thumbprint(holder);
        if (!(THUMB + thumb).equals(m.path("iss").asText())) throw new Problem(422, "open mandate: iss is not the holder key's thumbprint");
        if (!cfg.platformDid().equals(m.path("principals").path("platform").asText())) throw new Problem(422, "open mandate: principal_missing (platform)");
        JsonNode cnf = m.path("cnf").path("jwk");
        JsonNode agentJwk = m.path("principals").path("agent").path("agent_jwk");
        try {
            Jwk.toKey(cnf);
        } catch (IllegalArgumentException e) {
            throw new Problem(422, "open mandate: cnf.jwk " + e.getMessage());
        }
        if (!Jwk.thumbprint(cnf).equals(Jwk.thumbprint(agentJwk))) throw new Problem(422, "open mandate: cnf.jwk is not the agent principal's key");
        if (Jwk.thumbprint(cnf).equals(thumb)) throw new Problem(422, "open mandate: the agent key cannot be the human's key");
        long t = now.getAsLong(), iat = m.path("iat").asLong(), exp = m.path("exp").asLong();
        if (iat > t + cfg.skewSeconds() || exp <= t || exp <= iat) throw new Problem(422, "open mandate: iat/exp");
        JsonNode sl = m.path("status").path("status_list");
        int idx = sl.path("idx").asInt(-1);
        if (!cfg.statusUri().equals(sl.path("uri").asText())) throw new Problem(422, "open mandate: status list is not " + cfg.statusUri());
        if (idx < 0 || idx >= cfg.statusListSize()) throw new Problem(422, "open mandate: status index out of range");
        String action = m.path("action_schema").asText();
        if (!schemas.has(action)) throw new Problem(422, "open mandate: action_schema " + action + " is not a DIFME contract");
        JsonNode pc = m.path("policy_constraints");
        if (ProductMatch.ACTION.equals(action) && ProductMatch.boundsProblem(pc) != null)
            throw new Problem(422, "open mandate: an AccountOpenMandate needs policy_constraints." + ProductMatch.boundsProblem(pc));
        long maxOrder = pc.path("max_order_minor").asLong(), cap = pc.path("cap_minor").asLong();
        if (maxOrder > cap) throw new Problem(422, "open mandate: max_order_minor above cap_minor");
        if (PurchaseMatch.boundsProblem(pc, exp) != null) throw new Problem(422, "open mandate: " + PurchaseMatch.boundsProblem(pc, exp));
        String id = m.path("mandate_id").asText();
        String digest = B64.enc(jcsHash(m));
        SurfaceEvents.Event ev;
        try {
            ev = surface.verify(eventJws, deviceEat, holder, "register", id, digest, t);
        } catch (SurfaceEvents.Refused e) {
            throw new Problem(403, e.getMessage());
        }
        Set<String> steps = new LinkedHashSet<>();
        m.path("step_up_triggers").forEach(s -> steps.add(s.asText()));
        return db.tx(c -> {
            consume(c, ev, t);
            try (PreparedStatement p = c.prepareStatement("""
                    INSERT INTO vc_mandate (id, holder_thumb, jws, digest, holder_jwk, cnf_jwk, currency, max_order, cap, spent,
                      monthly_cap, counterparties, action_schema, max_depth, needs_esign, state, status_list, status_idx, exp, created_at)
                    VALUES (?,?,?,?,?,?,?,?,?,0,?,?,?,?,?,'registered',?,?,?,?)""")) {
                p.setString(1, id);
                p.setString(2, thumb);
                p.setString(3, jws);
                p.setString(4, digest);
                p.setString(5, holder.toString());
                p.setString(6, cnf.toString());
                p.setString(7, pc.path("currency").asText());
                p.setLong(8, maxOrder);
                p.setLong(9, cap);
                if (pc.has("monthly_cap_minor")) p.setLong(10, pc.path("monthly_cap_minor").asLong());
                else p.setNull(10, java.sql.Types.BIGINT);
                p.setString(11, pc.has("allowed_counterparties") ? pc.path("allowed_counterparties").toString() : null);
                p.setString(12, action);
                p.setInt(13, m.path("max_delegation_depth").asInt(1));
                p.setBoolean(14, steps.contains("esign"));
                p.setInt(15, cfg.statusListId());
                p.setInt(16, idx);
                p.setLong(17, exp);
                p.setLong(18, t);
                p.executeUpdate();
            } catch (SQLException e) {
                if (!Db.duplicate(e)) throw e;
                boolean sameId;
                try (PreparedStatement q = c.prepareStatement("SELECT 1 FROM vc_mandate WHERE id = ?")) {
                    c.rollback();
                    q.setString(1, id);
                    try (ResultSet r = q.executeQuery()) { sameId = r.next(); }
                }
                throw new Problem(sameId ? 409 : 422, sameId ? "mandate already registered" : "status index already taken; pick another");
            }
            outbox(c, id, idx, "VALID", "registered");
            return view(c, id);
        });
    }

    public View get(String id) {
        return db.read(c -> view(c, id));
    }

    /** {@code typ} of the proof a holder lists their mandates with. */
    public static final String LIST_TYP = "mandate-list+jwt";
    static final int LIST_MAX = 100;

    /** One of a holder's mandates, with what the human agreed to; the agent as the mandate names it. */
    public record Held(String mandate_id, String state, String agent, String vertical, String action_schema, String currency, long max_order_minor,
                       long cap_minor, Long monthly_cap_minor, long spent_minor, List<String> counterparties, List<String> step_ups, long iat, long exp) {}

    /** {@code more}: there are older ones than the {@value #LIST_MAX} given. */
    public record HeldList(List<Held> mandates, boolean more) {}

    /**
     * Every mandate signed by one holder key, newest first, whichever app or agent registered it. The proof is a JWT that
     * key signs now ({@code jwk} in its header, {@code aud} this service, {@code iat} within the clock skew): only the
     * device that gave the mandates can list them, and no account or name is asked for or learnt.
     */
    public HeldList held(String proof) {
        String thumb;
        try {
            Jws.Parsed p = Jws.parse(proof);
            JsonNode jwk = p.header().path("jwk");
            if (!LIST_TYP.equals(p.header().path("typ").asText())) throw new Problem(403, "proof: typ is not " + LIST_TYP);
            Jws.verify(proof, Jwk.toKey(jwk));
            if (!cfg.statusBase().equals(p.payload().path("aud").asText())) throw new Problem(403, "proof: aud is not " + cfg.statusBase());
            if (!p.payload().path("iat").isIntegralNumber() || Math.abs(now.getAsLong() - p.payload().path("iat").asLong()) > cfg.skewSeconds())
                throw new Problem(403, "proof: not made just now");
            thumb = Jwk.thumbprint(jwk);
        } catch (IllegalArgumentException e) {
            throw new Problem(403, "proof: " + e.getMessage());
        }
        return db.read(c -> {
            List<Held> out = new ArrayList<>();
            boolean more = false;
            try (PreparedStatement p = c.prepareStatement("""
                    SELECT id, state, jws, spent, exp, paused FROM vc_mandate WHERE holder_thumb = ? ORDER BY created_at DESC, id DESC LIMIT ?""")) {
                p.setString(1, thumb);
                p.setInt(2, LIST_MAX + 1);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) {
                        if (out.size() == LIST_MAX) more = true;
                        else out.add(held(r.getString(1), liveState(r.getString(2), r.getLong(5), r.getBoolean(6)), Jws.parse(r.getString(3)).payload(), r.getLong(4), r.getLong(5)));
                    }
                }
            }
            return new HeldList(out, more);
        });
    }

    private Held held(String id, String state, JsonNode m, long spent, long exp) {
        JsonNode pc = m.path("policy_constraints");
        List<String> to = new ArrayList<>(), steps = new ArrayList<>();
        pc.path("allowed_counterparties").forEach(x -> to.add(x.asText()));
        m.path("step_up_triggers").forEach(x -> steps.add(x.asText()));
        return new Held(id, state, m.path("principals").path("agent").path("workload").asText(), m.path("vertical").asText(),
                m.path("action_schema").asText(), pc.path("currency").asText(), pc.path("max_order_minor").asLong(), pc.path("cap_minor").asLong(),
                pc.has("monthly_cap_minor") ? pc.path("monthly_cap_minor").asLong() : null, spent, to, steps, m.path("iat").asLong(), exp);
    }

    private String liveState(String state, long exp, boolean paused) {
        return state.equals("revoked") ? state : now.getAsLong() > exp ? "expired" : paused ? "paused" : state;
    }

    /** The mandate's human confirmed {@code action} on their trusted surface; anything else is refused. */
    private SurfaceEvents.Event confirmed(String action, String id, String eventJws, String deviceEat, long t) {
        JsonNode holder = db.read(c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT holder_jwk FROM vc_mandate WHERE id = ?")) {
                p.setString(1, id);
                try (ResultSet r = p.executeQuery()) {
                    if (!r.next()) throw new Problem(404, "no mandate " + id);
                    return read(r.getString(1));
                }
            }
        });
        try {
            return surface.verify(eventJws, deviceEat, holder, action, id, null, t);
        } catch (SurfaceEvents.Refused e) {
            throw new Problem(403, e.getMessage());
        }
    }

    /**
     * The human pauses the mandate, or resumes it: while it is paused {@link #check} allows nothing under it, with or
     * without an approval, and its status-list entry reads SUSPENDED. 409 once it is revoked or expired.
     */
    public View pause(String id, boolean paused, String eventJws, String deviceEat) {
        long t = now.getAsLong();
        SurfaceEvents.Event ev = confirmed(paused ? "pause" : "resume", id, eventJws, deviceEat, t);
        return db.tx(c -> {
            consume(c, ev, t);
            int n;
            try (PreparedStatement p = c.prepareStatement("UPDATE vc_mandate SET paused = ? WHERE id = ? AND state <> 'revoked' AND exp >= ? AND paused <> ?")) {
                p.setBoolean(1, paused);
                p.setString(2, id);
                p.setLong(3, t);
                p.setBoolean(4, paused);
                n = p.executeUpdate();
            }
            View v = view(c, id);
            if (v.state().equals("revoked") || v.state().equals("expired")) throw new Problem(409, "mandate is " + v.state());
            if (n == 1) outbox(c, id, v.status_idx(), paused ? "SUSPENDED" : "VALID", paused ? "paused" : "resumed");
            return v;
        });
    }

    public View revoke(String id, String eventJws, String deviceEat) {
        long t = now.getAsLong();
        SurfaceEvents.Event ev = confirmed("revoke", id, eventJws, deviceEat, t);
        return db.tx(c -> {
            consume(c, ev, t);
            int n;
            try (PreparedStatement p = c.prepareStatement("UPDATE vc_mandate SET state = 'revoked' WHERE id = ? AND state <> 'revoked'")) {
                p.setString(1, id);
                n = p.executeUpdate();
            }
            View v = view(c, id);
            if (n == 1) outbox(c, id, v.status_idx(), "INVALID", "kill_switch");
            return v;
        });
    }

    /** Marks the open mandate signed once the eSign step-up completed (ADR-034 §4). */
    public void markSigned(String id, String esignTxn) {
        db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("UPDATE vc_mandate SET state = 'signed', esign_txn = ? WHERE id = ? AND state = 'registered'")) {
                p.setString(1, esignTxn);
                p.setString(2, id);
                if (p.executeUpdate() == 1) outbox(c, id, view(c, id).status_idx(), "VALID", "esigned");
            }
            return null;
        });
    }

    /** The holder key and the JCS digest of a registered open mandate (for the eSign port). */
    public record Registered(JsonNode holderJwk, ObjectNode mandate, String digest, String state) {}

    public Registered registered(String id) {
        return db.read(c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT holder_jwk, jws, digest, state, exp FROM vc_mandate WHERE id = ?")) {
                p.setString(1, id);
                try (ResultSet r = p.executeQuery()) {
                    if (!r.next()) throw new Problem(404, "no mandate " + id);
                    String st = r.getString(4);
                    if (!st.equals("revoked") && now.getAsLong() > r.getLong(5)) st = "expired";
                    return new Registered(read(r.getString(1)), Jws.parse(r.getString(2)).payload(), r.getString(3), st);
                }
            }
        });
    }

    // -------------------------------------------------------------------------------------------------------- closed

    public Check check(String id, String jws, List<String> chain) {
        return check(id, jws, chain, null, null);
    }

    /**
     * {@code eventJws}/{@code deviceEat}: the human's "approve" event for this one purchase, signed on the trusted
     * surface over the closed mandate's JCS digest. Required when the open mandate lists the passkey step-up (OfferMate:
     * the shopping agent prepares, only the shopper approves), when the purchase is outside what the agent may buy on its own
     * ({@link PurchaseMatch}, and {@code recurrence}), and when the open mandate names the one place purchases are sent to ({@code policy_constraints.ship_to}) and this one goes elsewhere: buying on its own never moves the
     * delivery address. Verified whenever one is sent, and spent with the reservation, so it approves exactly one closed
     * mandate, once.
     */
    public Check check(String id, String jws, List<String> chain, String eventJws, String deviceEat) {
        long t = now.getAsLong();
        record Stored(Row row, JsonNode open) {}
        Stored stored = db.read(c -> new Stored(row(c, id), openPayload(c, id)));
        Row o = stored.row;
        JsonNode open = stored.open;
        Jws.Parsed parsed;
        try {
            parsed = Jws.parse(jws);
        } catch (IllegalArgumentException e) {
            return refuse("malformed");
        }
        ObjectNode m = parsed.payload();
        if (!schemas.validate(CLOSED, m).isEmpty()) return refuse("malformed");
        if (!id.equals(m.path("open_mandate_id").asText()) || !o.digest.equals(m.path("open_mandate_digest").asText())) return refuse("other_mandate");
        List<String> links = chain != null ? chain : new ArrayList<>();
        if (chain == null) m.path("delegation_chain").forEach(l -> links.add(l.asText()));
        List<String> reasons = new ArrayList<>();
        long limit = o.maxOrder;
        try {
            DelegationChain.Result d = DelegationChain.verify(links, id, o.cnf, o.maxOrder, o.maxDepth, t);
            Jws.verify(jws, Jwk.toKey(d.signingJwk()));
            limit = d.maxOrderMinor();
        } catch (DelegationChain.TooDeep e) {
            reasons.add("chain_too_deep");
        } catch (IllegalArgumentException e) {
            reasons.add("bad_signature");
        }
        if (o.state.equals("revoked")) reasons.add("revoked");
        else if (o.paused) reasons.add("paused");
        if (t > o.exp) reasons.add("expired");
        if (o.needsEsign && !o.state.equals("signed") && !o.state.equals("revoked")) reasons.add("not_signed");
        if (!o.currency.equals(m.path("currency").asText())) reasons.add("currency_mismatch");
        if (o.counterparties != null) {
            boolean ok = false;
            for (JsonNode cp : o.counterparties) ok |= cp.asText().equals(m.path("counterparty").asText());
            if (!ok) reasons.add("counterparty_not_allowed");
        }
        long amount = Math.addExact(m.path("amount_minor").asLong(), m.path("fee_minor").asLong(0));
        if (amount > limit) reasons.add("over_order_cap");
        if (o.spent + amount > o.cap) reasons.add("over_cumulative_cap");
        if (!schemas.validate(o.actionSchema, m.path("action")).isEmpty()) reasons.add("action_schema");
        else if (ProductMatch.ACTION.equals(o.actionSchema)) reasons.addAll(products.check(open.path("policy_constraints"), m.path("action")));
        boolean approvalNeeded = false;
        for (JsonNode s : open.path("step_up_triggers")) approvalNeeded |= "passkey".equals(s.asText());
        List<String> outside = PurchaseMatch.outside(open.path("policy_constraints"), m, t);
        approvalNeeded |= !outside.isEmpty();
        JsonNode shipTo = open.path("policy_constraints").path("ship_to");
        if (!shipTo.isMissingNode()) approvalNeeded |= !shipTo.equals(m.path("document_hashes").path("ship_to"));
        SurfaceEvents.Event approval = null;
        if (eventJws != null || deviceEat != null || approvalNeeded) {
            if (eventJws == null || deviceEat == null) {
                reasons.addAll(outside);
                reasons.add("approval_required");
            }
            else {
                try {
                    approval = surface.verify(eventJws, deviceEat, open.path("principals").path("human").path("holder_jwk"), "approve", id,
                            B64.enc(jcsHash(m)), t);
                } catch (SurfaceEvents.Refused e) {
                    reasons.add("approval_refused");
                }
            }
        }
        if (!reasons.isEmpty()) return new Check(false, reasons, Math.max(0, o.cap - o.spent));
        SurfaceEvents.Event approved = approval;
        String nonce = m.path("nonce").asText(), closedId = m.path("mandate_id").asText();
        String month = Instant.ofEpochSecond(t).atOffset(ZoneOffset.ofHoursMinutes(5, 30)).toLocalDate().toString().substring(0, 7);
        return inTurn(id, c -> {
            // First the mandate's row: the live re-check of state, expiry and cap, and the reservation, in one conditional
            // update (a revoke committed since the read wins). It also holds back other purchases of this mandate; writing
            // the nonce first deadlocked them, for the database is serializable and a mandate's nonces share a lock.
            long remaining;
            try (PreparedStatement p = c.prepareStatement("""
                    UPDATE vc_mandate SET spent = spent + ? WHERE id = ? AND exp >= ? AND spent + ? <= cap AND paused = FALSE
                      AND (state = 'signed' OR (state = 'registered' AND needs_esign = FALSE))""", new String[] {"cap", "spent"})) {
                p.setLong(1, amount);
                p.setString(2, id);
                p.setLong(3, t);
                p.setLong(4, amount);
                if (p.executeUpdate() != 1) {
                    c.rollback();
                    Row now2 = row(c, id);
                    return new Check(false, List.of(now2.state.equals("revoked") ? "revoked" : t > now2.exp ? "expired" : now2.paused ? "paused" : "over_cumulative_cap"),
                            Math.max(0, now2.cap - now2.spent));
                }
                try (ResultSet r = p.getGeneratedKeys()) {
                    r.next();
                    remaining = r.getLong(1) - r.getLong(2);
                }
            }
            try (PreparedStatement p = c.prepareStatement("INSERT INTO vc_nonce (mandate_id, nonce, closed_id, amount, at) VALUES (?,?,?,?,?)")) {
                p.setString(1, id);
                p.setString(2, nonce);
                p.setString(3, closedId);
                p.setLong(4, amount);
                p.setLong(5, t);
                p.executeUpdate();
            } catch (SQLException e) {
                if (!Db.duplicate(e)) throw e;
                c.rollback();
                return refuse("nonce_reused");
            }
            if (approved != null) {
                try {
                    consume(c, approved, t);
                } catch (Problem e) {
                    c.rollback();
                    return refuse("approval_refused");     // the same approval a second time
                }
            }
            if (o.monthlyCap != null && !reserveMonth(c, id, month, amount, o.monthlyCap)) {
                c.rollback();
                return new Check(false, List.of("over_cumulative_cap"), Math.max(0, o.cap - o.spent));
            }
            JsonNode often = open.path("policy_constraints").path("recurrence");
            // counted with this one, after the update above took the mandate's row: two at once can't both be the last
            if (approved == null && often.isObject()
                    && kept(c, id, PurchaseMatch.periodStart(often.path("every").asText(), t)) > often.path("purchases").asInt()) {
                c.rollback();
                return new Check(false, List.of("too_often", "approval_required"), Math.max(0, o.cap - o.spent));
            }
            return new Check(true, List.of(), remaining);
        });
    }

    /**
     * One transaction that spends from or gives back to a mandate, after the ones before it in this process. They would
     * wait for the mandate's row in any case; waiting here, in order, they hold no database connection, so one busy
     * mandate doesn't keep the others from theirs. The row's lock still decides between processes.
     */
    private <T> T inTurn(String id, Db.Tx<T> tx) {
        ReentrantLock turn = turns[Math.floorMod(id.hashCode(), turns.length)];
        turn.lock();
        try {
            return db.tx(tx);
        } finally {
            turn.unlock();
        }
    }

    /** Takes the mandate's row before anything is written under it (see {@link #check}). */
    private static void lock(Connection c, String id) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT id FROM vc_mandate WHERE id = ? FOR UPDATE")) {
            p.setString(1, id);
            try (ResultSet r = p.executeQuery()) {
                if (!r.next()) throw new Problem(404, "no mandate " + id);
            }
        }
    }

    /** The purchases allowed since {@code from} whose reservation was not given back. */
    private static int kept(Connection c, String id, long from) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("""
                SELECT count(*) FROM vc_nonce n WHERE n.mandate_id = ? AND n.at >= ?
                  AND NOT EXISTS (SELECT 1 FROM vc_release r WHERE r.mandate_id = n.mandate_id AND r.closed_id = n.closed_id)""")) {
            p.setString(1, id);
            p.setLong(2, from);
            try (ResultSet r = p.executeQuery()) {
                r.next();
                return r.getInt(1);
            }
        }
    }

    /** Adds to the month's spending unless that passes the limit; the caller holds the mandate's row. */
    private static boolean reserveMonth(Connection c, String id, String month, long amount, long monthlyCap) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("UPDATE vc_spend_month SET spent = spent + ? WHERE mandate_id = ? AND period = ? AND spent + ? <= ?")) {
            p.setLong(1, amount);
            p.setString(2, id);
            p.setString(3, month);
            p.setLong(4, amount);
            p.setLong(5, monthlyCap);
            if (p.executeUpdate() == 1) return true;
        }
        if (amount > monthlyCap) return false;
        try (PreparedStatement p = c.prepareStatement("INSERT INTO vc_spend_month (mandate_id, period, spent) VALUES (?,?,?)")) {
            p.setString(1, id);
            p.setString(2, month);
            p.setLong(3, amount);
            return p.executeUpdate() == 1;
        } catch (SQLException e) {
            if (!Db.duplicate(e)) throw e;
            return false;       // the month has its row, so it was the limit that stopped the update
        }
    }

    /** What a release did: the amount given back (0 when it was already released) and the cap left. */
    public record Release(String closedMandateId, long releasedMinor, boolean alreadyReleased, long remainingMinor) {}

    /**
     * Gives back what an allowed closed mandate reserved when its payment then failed (ADR-035). The nonce stays
     * consumed, so the same closed mandate cannot be presented again; the agent signs a new one. Idempotent per closed
     * mandate: a second release returns the first one's amount with alreadyReleased set and changes nothing.
     */
    public Release release(String id, String closedId, String reason) {
        long t = now.getAsLong();
        return inTurn(id, c -> {
            lock(c, id);
            long amount, at;
            try (PreparedStatement p = c.prepareStatement("SELECT amount, at FROM vc_nonce WHERE mandate_id = ? AND closed_id = ?")) {
                p.setString(1, id);
                p.setString(2, closedId);
                try (ResultSet r = p.executeQuery()) {
                    if (!r.next()) throw new Problem(404, "no allowed closed mandate " + closedId + " under " + id);
                    amount = r.getLong(1);
                    at = r.getLong(2);
                }
            }
            try (PreparedStatement p = c.prepareStatement("INSERT INTO vc_release (mandate_id, closed_id, amount, reason, at) VALUES (?,?,?,?,?)")) {
                p.setString(1, id);
                p.setString(2, closedId);
                p.setLong(3, amount);
                p.setString(4, reason);
                p.setLong(5, t);
                p.executeUpdate();
            } catch (SQLException e) {
                if (!Db.duplicate(e)) throw e;
                c.rollback();
                Row o = row(c, id);
                return new Release(closedId, amount, true, Math.max(0, o.cap - o.spent));
            }
            try (PreparedStatement p = c.prepareStatement("UPDATE vc_mandate SET spent = spent - ? WHERE id = ? AND spent >= ?")) {
                p.setLong(1, amount);
                p.setString(2, id);
                p.setLong(3, amount);
                if (p.executeUpdate() != 1) throw new IllegalStateException("mandate " + id + " spent below a reservation");
            }
            String month = Instant.ofEpochSecond(at).atOffset(ZoneOffset.ofHoursMinutes(5, 30)).toLocalDate().toString().substring(0, 7);
            try (PreparedStatement p = c.prepareStatement("UPDATE vc_spend_month SET spent = spent - ? WHERE mandate_id = ? AND period = ? AND spent >= ?")) {
                p.setLong(1, amount);
                p.setString(2, id);
                p.setString(3, month);
                p.setLong(4, amount);
                p.executeUpdate(); // no row when the mandate has no monthly cap
            }
            Row o = row(c, id);
            return new Release(closedId, amount, false, o.cap - o.spent);
        });
    }

    private static Check refuse(String reason) {
        return new Check(false, List.of(reason), null);
    }

    // -------------------------------------------------------------------------------------------------------- status

    /** The status list as it is now: a revoked mandate's entry is INVALID, a paused one's SUSPENDED. */
    public StatusList statusList(int listId) {
        if (listId != cfg.statusListId()) throw new Problem(404, "no status list " + listId);
        return db.read(c -> {
            StatusList l = new StatusList(cfg.statusListSize(), 2);
            try (PreparedStatement p = c.prepareStatement("SELECT status_idx, state FROM vc_mandate WHERE status_list = ? AND (state = 'revoked' OR paused = TRUE)")) {
                p.setInt(1, listId);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) l.set(r.getInt(1), r.getString(2).equals("revoked") ? StatusList.INVALID : StatusList.SUSPENDED);
                }
            }
            return l;
        });
    }

    public String statusUri() { return cfg.statusUri(); }

    // -------------------------------------------------------------------------------------------------------- helpers

    record Row(String state, String digest, JsonNode cnf, String currency, long maxOrder, long cap, long spent, Long monthlyCap,
               JsonNode counterparties, String actionSchema, int maxDepth, boolean needsEsign, int statusIdx, long exp, String esignTxn,
               String holderThumb, boolean paused) {}

    private static Row row(Connection c, String id) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("""
                SELECT state, digest, cnf_jwk, currency, max_order, cap, spent, monthly_cap, counterparties, action_schema,
                  max_depth, needs_esign, status_idx, exp, esign_txn, holder_thumb, paused FROM vc_mandate WHERE id = ?""")) {
            p.setString(1, id);
            try (ResultSet r = p.executeQuery()) {
                if (!r.next()) throw new Problem(404, "no mandate " + id);
                long mc = r.getLong(8);
                Long monthly = r.wasNull() ? null : mc;
                String cps = r.getString(9);
                return new Row(r.getString(1), r.getString(2), read(r.getString(3)), r.getString(4), r.getLong(5), r.getLong(6),
                        r.getLong(7), monthly, cps == null ? null : read(cps), r.getString(10), r.getInt(11), r.getBoolean(12),
                        r.getInt(13), r.getLong(14), r.getString(15), r.getString(16), r.getBoolean(17));
            }
        }
    }

    /** The registered open mandate's payload (its signed JWS as stored). */
    private static JsonNode openPayload(Connection c, String id) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT jws FROM vc_mandate WHERE id = ?")) {
            p.setString(1, id);
            try (ResultSet r = p.executeQuery()) {
                if (!r.next()) throw new Problem(404, "no mandate " + id);
                return Jws.parse(r.getString(1)).payload();
            }
        }
    }

    private View view(Connection c, String id) throws SQLException {
        Row r = row(c, id);
        // holder_jkt: the RFC 7638 thumbprint of the human's key, so a facade can check a mandate is its customer's
        return new View(id, liveState(r.state, r.exp, r.paused), r.statusIdx, r.spent, r.cap, r.esignTxn, r.currency, r.maxOrder, r.actionSchema, r.needsEsign, r.exp, r.holderThumb);
    }

    /** Spends a trusted-surface event's jti inside the caller's transaction; a second use is 403. */
    public static void consume(Connection c, SurfaceEvents.Event ev, long t) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("INSERT INTO vc_surface_event (jti, mandate_id, action, at) VALUES (?,?,?,?)")) {
            p.setString(1, ev.jti());
            p.setString(2, ev.mandateId());
            p.setString(3, ev.action());
            p.setLong(4, t);
            p.executeUpdate();
        } catch (SQLException e) {
            if (Db.duplicate(e)) throw new Problem(403, "trusted-surface event already used");
            throw e;
        }
    }

    private void outbox(Connection c, String id, int idx, String status, String reason) throws SQLException {
        ObjectNode ev = JSON.createObjectNode().put("mandate_id", id).put("status_idx", idx).put("status", status).put("reason", reason);
        try (PreparedStatement p = c.prepareStatement("""
                INSERT INTO vc_outbox (id, aggregate_type, aggregate_id, type, payload, trace_id, event_timestamp) VALUES (?,?,?,?,?,?,?)""")) {
            p.setString(1, uuid7());
            p.setString(2, "mandates.status.v1");
            p.setString(3, id);
            p.setString(4, "dev.difme.mandate.status.changed");
            p.setString(5, ev.toString());
            p.setString(6, null);
            p.setTimestamp(7, java.sql.Timestamp.from(Instant.ofEpochSecond(now.getAsLong())));
            p.executeUpdate();
        }
    }

    /** JSON text of a record or map (responses are kept verbatim by the idempotency store). */
    public static String json(Object o) {
        try {
            return JSON.writeValueAsString(o);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    static JsonNode read(String s) {
        try {
            return JSON.readTree(s);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }


    /** UUIDv7 (RFC 9562): 48-bit Unix milliseconds, version 7, variant 10, the rest random. */
    public static String uuid7() { return dev.difme.vc.store.Ids.uuid7(); }
}
