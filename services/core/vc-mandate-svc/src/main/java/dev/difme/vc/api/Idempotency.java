package dev.difme.vc.api;

import dev.difme.vc.jose.B64;
import dev.difme.vc.mandate.Mandates;
import dev.difme.vc.store.Db;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.function.Supplier;

/**
 * Idempotency-Key on every POST: the first answer for (key, operation) is kept with the body's hash; the same key and
 * body get that answer again, the same key with another body gets 409. The real guard against double execution is in
 * the operation itself (the closed mandate's nonce, the mandate id, the single-use surface event).
 */
@Singleton
public class Idempotency {
    static final String UUID7 = "^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$";
    @Inject Db db;

    public Response run(String key, String op, String body, Supplier<Response> action) {
        return run(key, op, body, action, java.util.function.UnaryOperator.identity());
    }

    /**
     * As {@link #run(String, String, String, Supplier)}, keeping {@code keep(response)} instead of the response: the
     * OVSE keeps its answer without the disclosed claims, which live only under the consent (sealed, deletable).
     */
    public Response run(String key, String op, String body, Supplier<Response> action, java.util.function.UnaryOperator<String> keep) {
        if (key == null || !key.matches(UUID7)) return Problems.of(400, "Idempotency-Key: a UUIDv7 is required");
        String hash = B64.sha256b64(B64.enc(body == null ? "" : body));
        Response kept = db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT body_hash, status, response FROM vc_idem WHERE k = ? AND op = ?")) {
                p.setString(1, key);
                p.setString(2, op);
                try (ResultSet r = p.executeQuery()) {
                    if (!r.next()) return null;
                    if (!r.getString(1).equals(hash)) return Problems.of(409, "Idempotency-Key reused with a different body");
                    return Response.status(r.getInt(2)).type(r.getInt(2) >= 400 ? Problems.TYPE : MediaType.APPLICATION_JSON).entity(r.getString(3)).build();
                }
            }
        });
        if (kept != null) return kept;
        Response r = action.get();
        if (r.getStatus() >= 500) return r; // not kept: a retry may succeed
        String entity = r.getEntity() instanceof String s ? s : Mandates.json(r.getEntity());
        db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("INSERT INTO vc_idem (k, op, body_hash, status, response, at) VALUES (?,?,?,?,?,?)")) {
                p.setString(1, key);
                p.setString(2, op);
                p.setString(3, hash);
                p.setInt(4, r.getStatus());
                p.setString(5, r.getStatus() < 300 ? keep.apply(entity) : entity);
                p.setLong(6, System.currentTimeMillis() / 1000);
                p.executeUpdate();
            } catch (SQLException e) {
                if (!Db.duplicate(e)) throw e; // a concurrent request with the same key kept its answer first
            }
            return null;
        });
        return Response.fromResponse(r).entity(entity).build();
    }
}
