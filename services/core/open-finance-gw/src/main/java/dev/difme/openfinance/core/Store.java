package dev.difme.openfinance.core;

import com.fasterxml.jackson.databind.JsonNode;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.store.Db;
import dev.difme.vc.store.Ids;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/** SQL of the gateway. Methods that take a connection run inside the caller's transaction. */
public final class Store {
    public final Db db;

    public Store(Db db) { this.db = db; }

    /** An agent has a key; an assistant has none ({@code jwk} is empty) and a {@code budget} its customers are asked for. */
    public record Client(String id, String name, JsonNode jwk, JsonNode redirects, JsonNode budget) {
        /** An assistant on the customer's own computer listens there, on a port it only knows when it starts (RFC 8252, 7.3). */
        public static final String LOOPBACK = "http://(127\\.0\\.0\\.1|\\[::1]|localhost)/[A-Za-z0-9._~/-]{0,200}";

        public boolean assistant() { return budget != null; }

        /** Exactly a registered address, but any port on this computer where a loopback address is registered. */
        public boolean returnsTo(String uri) {
            if (uri == null) return false;
            for (JsonNode r : redirects) {
                String known = r.asText();
                if (known.equals(uri)) return true;
                if (!known.matches(LOOPBACK)) continue;
                int path = known.indexOf('/', "http://".length());
                if (uri.startsWith(known.substring(0, path) + ":") && uri.endsWith(known.substring(path))
                        && uri.length() > known.length() && uri.substring(path + 1, uri.length() - known.length() + path).matches("[1-9][0-9]{0,4}")) return true;
            }
            return false;
        }
    }

    public record Request(String id, String clientId, String redirectUri, String challenge, String jkt, String clientState, JsonNode details,
                          String action, String grantId, String customer, String account, String state, long exp) {}

    public record Grant(String id, String clientId, String customer, String account, String level, JsonNode details, int version, String state,
                        String approvalId, long createdAt, long updatedAt, long exp) {
        public boolean live(long now) { return state.equals("ACTIVE") && now < exp; }
        public boolean write() { return level.equals("write"); }
    }

    public record Code(String grantId, int version, String clientId, String redirectUri, String challenge, String jkt, long exp, boolean used) {}

    public record Token(String kind, String grantId, int version, String jkt, long exp) {}

    public record Service(String id, String grantId, String verb, JsonNode body, String state, Long holdUntil, long at, String confirmation, JsonNode answer) {}

    public record Audit(String grantId, String actor, String action, String subject, String outcome, long at) {}

    @FunctionalInterface
    interface Row<T> { T read(ResultSet r) throws SQLException; }

    static <T> List<T> all(Connection c, Row<T> row, String sql, Object... args) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
            try (ResultSet r = p.executeQuery()) {
                List<T> out = new ArrayList<>();
                while (r.next()) out.add(row.read(r));
                return out;
            }
        }
    }

    static <T> T one(Connection c, Row<T> row, String sql, Object... args) throws SQLException {
        List<T> l = all(c, row, sql, args);
        return l.isEmpty() ? null : l.get(0);
    }

    static int run(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
            return p.executeUpdate();
        }
    }

    static JsonNode json(String s) {
        try {
            return s == null ? null : Jwk.JSON.readTree(s);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("stored JSON unreadable", e);
        }
    }

    // ---- clients, replay ----

    public Client client(String id) {
        return db.tx(c -> one(c, r -> new Client(r.getString(1), r.getString(2), json(r.getString(3)), json(r.getString(4)), json(r.getString(5))),
                "SELECT id, name, jwk, redirects, budget FROM of_client WHERE id = ?", id));
    }

    /** Registers a client once; false when the id is taken by another key, or by the other kind. */
    public boolean register(Client k, long now) {
        return db.tx(c -> {
            String budget = k.assistant() ? k.budget().toString() : null;
            String[] had = one(c, r -> new String[] {r.getString(1), r.getString(2)}, "SELECT jwk, budget FROM of_client WHERE id = ?", k.id());
            if (had != null) {
                if ((had[1] != null) != k.assistant() || !k.assistant() && !Jwk.thumbprint(json(had[0])).equals(Jwk.thumbprint(k.jwk()))) return false;
                run(c, "UPDATE of_client SET name = ?, redirects = ?, budget = ? WHERE id = ?", k.name(), k.redirects().toString(), budget, k.id());
                return true;
            }
            run(c, "INSERT INTO of_client (id, name, jwk, redirects, budget, created_at) VALUES (?,?,?,?,?,?)", k.id(), k.name(), k.jwk().toString(), k.redirects().toString(), budget, now);
            return true;
        });
    }

    public boolean first(String kind, String id, long exp) {
        return db.tx(c -> run(c, "INSERT INTO of_spent (kind, id, exp) VALUES (?,?,?) ON CONFLICT DO NOTHING", kind, id, exp) == 1);
    }

    /** Drops what no longer matters: spent ids past their expiry, dead tokens, codes and unanswered requests. */
    public void sweep(long now) {
        db.tx(c -> {
            run(c, "DELETE FROM of_spent WHERE exp < ?", now);
            run(c, "DELETE FROM of_token WHERE exp < ?", now);
            run(c, "DELETE FROM of_code WHERE exp < ?", now - 86400);
            run(c, "DELETE FROM of_request WHERE exp < ? OR exp < ? AND customer IS NULL", now - 86400, now); // nobody opened it: anyone can make an assistant's
            run(c, "UPDATE of_mandate SET state = 'ENDING' WHERE state = 'NEW' AND at < ?", now - 300); // its approval never completed
            run(c, "UPDATE of_service SET state = 'REFUSED', hold_until = NULL WHERE state = 'HELD' AND hold_until <= ?", now);
            return null;
        });
    }

    // ---- requests, grants ----

    private static final String REQ = "SELECT id, client_id, redirect_uri, challenge, jkt, client_state, details, action, grant_id, customer, account, state, exp FROM of_request ";

    private static Request request(ResultSet r) throws SQLException {
        return new Request(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getString(6), json(r.getString(7)),
                r.getString(8), r.getString(9), r.getString(10), r.getString(11), r.getString(12), r.getLong(13));
    }

    static Request requestByUri(Connection c, String hash) throws SQLException { return one(c, Store::request, REQ + "WHERE uri_hash = ? FOR UPDATE", hash); }

    static Request requestById(Connection c, String id) throws SQLException { return one(c, Store::request, REQ + "WHERE id = ? FOR UPDATE", id); }

    private static final String GRANT = "SELECT id, client_id, customer, account, level, details, version, state, approval_id, created_at, updated_at, exp FROM of_grant ";

    private static Grant grant(ResultSet r) throws SQLException {
        return new Grant(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), json(r.getString(6)), r.getInt(7), r.getString(8),
                r.getString(9), r.getLong(10), r.getLong(11), r.getLong(12));
    }

    static Grant lockGrant(Connection c, String id) throws SQLException { return one(c, Store::grant, GRANT + "WHERE id = ? FOR UPDATE", id); }

    public Grant grant(String id) { return db.tx(c -> one(c, Store::grant, GRANT + "WHERE id = ?", id)); }

    public List<Grant> grants(String customer) {
        return db.tx(c -> all(c, Store::grant, GRANT + "WHERE customer = ? ORDER BY updated_at DESC, id", customer));
    }

    static Code code(Connection c, String hash) throws SQLException {
        return one(c, r -> new Code(r.getString(1), r.getInt(2), r.getString(3), r.getString(4), r.getString(5), r.getString(6), r.getLong(7), r.getBoolean(8)),
                "SELECT grant_id, version, client_id, redirect_uri, challenge, jkt, exp, used FROM of_code WHERE hash = ? FOR UPDATE", hash);
    }

    static Token token(Connection c, String hash) throws SQLException {
        return one(c, r -> new Token(r.getString(1), r.getString(2), r.getInt(3), r.getString(4), r.getLong(5)),
                "SELECT kind, grant_id, version, jkt, exp FROM of_token WHERE hash = ?", hash);
    }

    // ---- mandates on the rail ----

    public List<String> mandates(String grantId) {
        return db.tx(c -> all(c, r -> r.getString(1), "SELECT id FROM of_mandate WHERE grant_id = ? AND state = 'LIVE' ORDER BY id", grantId));
    }

    public List<String> ending() { return db.tx(c -> all(c, r -> r.getString(1), "SELECT id FROM of_mandate WHERE state = 'ENDING'")); }

    public void ended(String mandate) { db.tx(c -> run(c, "UPDATE of_mandate SET state = 'ENDED' WHERE id = ? AND state = 'ENDING'", mandate)); }

    // ---- services ----

    private static final String SVC = "SELECT id, grant_id, verb, body, state, hold_until, at, confirmation, answer FROM of_service ";

    private static Service service(ResultSet r) throws SQLException {
        long h = r.getLong(6);
        Long hold = r.wasNull() ? null : h;
        return new Service(r.getString(1), r.getString(2), r.getString(3), json(r.getString(4)), r.getString(5), hold, r.getLong(7), r.getString(8), json(r.getString(9)));
    }

    static Service lockService(Connection c, String id) throws SQLException { return one(c, Store::service, SVC + "WHERE id = ? FOR UPDATE", id); }

    public Service service(String id) { return db.tx(c -> one(c, Store::service, SVC + "WHERE id = ?", id)); }

    public List<Service> services(String grantId) { return db.tx(c -> all(c, Store::service, SVC + "WHERE grant_id = ? ORDER BY id", grantId)); }

    /** What the bank has yet to answer, oldest first. */
    public List<Service> accepted(int limit) {
        return db.tx(c -> all(c, Store::service, SVC + "WHERE state = 'ACCEPTED' ORDER BY at, id LIMIT " + limit));
    }

    // ---- audit ----

    static void audit(Connection c, Grant g, String actor, String action, String subject, String outcome, long now) throws SQLException {
        run(c, "INSERT INTO of_audit (id, grant_id, customer, actor, action, subject, outcome, at) VALUES (?,?,?,?,?,?,?,?)",
                Ids.uuid7(), g.id(), g.customer(), actor, action, subject, outcome, now);
    }

    public void audit(Grant g, String actor, String action, String subject, String outcome, long now) {
        db.tx(c -> { audit(c, g, actor, action, subject, outcome, now); return null; });
    }

    public List<Audit> audits(String customer, int limit) {
        return db.tx(c -> all(c, r -> new Audit(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getLong(6)),
                "SELECT grant_id, actor, action, subject, outcome, at FROM of_audit WHERE customer = ? ORDER BY at DESC, id DESC LIMIT " + limit, customer));
    }
}
