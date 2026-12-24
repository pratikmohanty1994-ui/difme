package dev.difme.aa.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import dev.difme.vc.store.Db;
import java.security.PublicKey;
import java.security.interfaces.RSAPublicKey;
import java.util.function.LongSupplier;

/**
 * Who may speak to the enclave. Every request is a compact JWS under the party's registered key that names the enclave
 * ({@code aud}), the request path, the time and a once-only id, so that a message for one purpose is worth nothing for another.
 */
public final class Parties {
    public enum Role { AA, PROVIDER, INSTITUTION, OPERATOR, CERTIFIER }

    public record Party(String id, Role role, String name, JsonNode jwk, JsonNode encJwk) {}

    /** A verified request: who signed it, what it says, and the signed text itself as evidence. */
    public record Call(Party party, ObjectNode body, String jws) {}

    static final String ID = "[a-z][a-z0-9-]{1,47}";
    private static final long SKEW = 120;
    private final Db db;
    private final String audience;
    private final LongSupplier now;

    public Parties(Db db, String audience, LongSupplier now) {
        this.db = db;
        this.audience = audience;
        this.now = now;
    }

    public void register(String id, JsonNode b) {
        if (!id.matches(ID)) throw new Refused(400, "id: a lower-case name of 2 to 48 characters");
        Role role;
        try {
            role = Role.valueOf(b.path("role").asText().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new Refused(400, "role: aa, provider, institution, operator or certifier");
        }
        String name = b.path("name").asText();
        if (name.isBlank() || name.length() > 80) throw new Refused(400, "name: 1 to 80 characters");
        key(b.path("jwk"), false);
        boolean keeps = role == Role.INSTITUTION;
        if (keeps) key(b.path("enc_jwk"), true);
        db.tx(c -> {
            // a party keeps its role: what it signed in that role is evidence
            Party had = find(c, id);
            if (had != null && had.role() != role) throw new Refused(409, id + " is registered as " + had.role().name().toLowerCase(java.util.Locale.ROOT));
            Object[] v = {role.name(), name, b.path("jwk").toString(), keeps ? b.path("enc_jwk").toString() : null, id};
            if (Sql.run(c, "UPDATE aa_party SET role = ?, name = ?, jwk = ?, enc_jwk = ? WHERE id = ?", v) == 0)
                Sql.run(c, "INSERT INTO aa_party (role, name, jwk, enc_jwk, id) VALUES (?,?,?,?,?)", v);
            return null;
        });
    }

    private static PublicKey key(JsonNode jwk, boolean encryption) {
        try {
            PublicKey k = Jwk.toKey(jwk);
            if (encryption && !(k instanceof RSAPublicKey)) throw new IllegalArgumentException("jwk: an RSA key is needed for encryption");
            return k;
        } catch (IllegalArgumentException e) {
            throw new Refused(400, (encryption ? "enc_" : "") + e.getMessage());
        }
    }

    static Party find(java.sql.Connection c, String id) throws java.sql.SQLException {
        return Sql.one(c, r -> new Party(r.getString(1), Role.valueOf(r.getString(2)), r.getString(3), Sql.json(r.getString(4)), Sql.json(r.getString(5))),
                "SELECT id, role, name, jwk, enc_jwk FROM aa_party WHERE id = ?", id);
    }

    /** The party behind {@code jws} when it is a fresh, unused request for {@code path} from one of {@code roles}. */
    public Call open(String jws, String path, Role... roles) {
        Jws.Parsed p;
        try {
            p = Jws.parse(jws == null ? null : jws.strip());
        } catch (IllegalArgumentException e) {
            throw new Refused(400, "the body must be a signed request (compact JWS)");
        }
        String kid = p.header().path("kid").asText();
        Party who = kid.matches(ID) ? db.tx(c -> find(c, kid)) : null;
        long t = now.getAsLong();
        ObjectNode b = p.payload();
        try {
            if (who == null) throw new IllegalArgumentException("unknown signer");
            if (!"aa-request+jwt".equals(p.header().path("typ").asText())) throw new IllegalArgumentException("typ must be aa-request+jwt");
            Jws.verify(jws.strip(), Jwk.toKey(who.jwk()));
            if (!audience.equals(b.path("aud").asText())) throw new IllegalArgumentException("aud is not this enclave");
            if (!path.equals(b.path("path").asText())) throw new IllegalArgumentException("signed for another path");
            if (!b.path("iat").isIntegralNumber() || Math.abs(t - b.path("iat").asLong()) > SKEW) throw new IllegalArgumentException("iat is not now");
            if (!b.path("jti").asText().matches("[A-Za-z0-9_-]{16,64}")) throw new IllegalArgumentException("jti: 16 to 64 of A-Z a-z 0-9 _ -");
        } catch (IllegalArgumentException e) {
            throw new Refused(401, "request refused: " + e.getMessage());
        }
        if (!java.util.List.of(roles).contains(who.role())) throw new Refused(403, "not for a party in your role");
        int fresh = db.tx(c -> Sql.run(c, "INSERT INTO aa_spent (party, jti, exp) VALUES (?,?,?) ON CONFLICT DO NOTHING", kid, b.path("jti").asText(), t + 2 * SKEW + 1));
        if (fresh == 0) throw new Refused(409, "this request was already used; sign a new one");
        return new Call(who, b, jws.strip());
    }

    public void sweep() {
        db.tx(c -> Sql.run(c, "DELETE FROM aa_spent WHERE exp < ?", now.getAsLong()));
    }
}
