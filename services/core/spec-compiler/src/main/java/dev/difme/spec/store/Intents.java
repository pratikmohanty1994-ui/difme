package dev.difme.spec.store;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/** The rounds of each intent, in order; a round once written is never changed. */
public final class Intents {
    public record Round(String intentId, int round, String openMandateId, String buyer, String pack, String bodyHash, String route,
                        String status, String reason, String specDigest, String counterexamples, String response, long at) {}

    /** Another submission of the same intent wrote this round first. */
    public static final class Conflict extends RuntimeException {
        public Conflict() { super("another submission of this intent was recorded at the same time; submit again"); }
    }

    private final Db db;

    public Intents(Db db) {
        this.db = db;
    }

    public List<Round> rounds(String intentId) {
        return db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("""
                    SELECT intent_id, round, open_mandate_id, buyer, pack, body_hash, route, status, reason, spec_digest, counterexamples,
                      response, at FROM spec_intent_round WHERE intent_id = ? ORDER BY round""")) {
                p.setString(1, intentId);
                List<Round> out = new ArrayList<>();
                try (ResultSet r = p.executeQuery()) {
                    while (r.next())
                        out.add(new Round(r.getString(1), r.getInt(2), r.getString(3), r.getString(4), r.getString(5), r.getString(6), r.getString(7),
                                r.getString(8), r.getString(9), r.getString(10), r.getString(11), r.getString(12), r.getLong(13)));
                }
                return out;
            }
        });
    }

    public void append(Round x) {
        db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("""
                    INSERT INTO spec_intent_round (intent_id, round, open_mandate_id, buyer, pack, body_hash, route, status, reason, spec_digest,
                      counterexamples, response, at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)""")) {
                p.setString(1, x.intentId());
                p.setInt(2, x.round());
                p.setString(3, x.openMandateId());
                p.setString(4, x.buyer());
                p.setString(5, x.pack());
                p.setString(6, x.bodyHash());
                p.setString(7, x.route());
                p.setString(8, x.status());
                p.setString(9, x.reason());
                p.setString(10, x.specDigest());
                p.setString(11, x.counterexamples());
                p.setString(12, x.response());
                p.setLong(13, x.at());
                p.executeUpdate();
            } catch (SQLException e) {
                if (Db.duplicate(e)) throw new Conflict();
                throw e;
            }
            return null;
        });
    }
}
