package dev.difme.aa.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.aa.ports.Ports;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import java.security.PublicKey;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * The receipt chain of each consent: signed by the enclave, numbered from 1, every entry holding the hash of the one
 * before it. Entries are written under the lock on the consent's row, in the transaction of what they record.
 */
public final class Receipts {
    private final Ports.Keys keys;
    private final String issuer;
    private final LongSupplier now;

    public Receipts(Ports.Keys keys, String issuer, LongSupplier now) {
        this.keys = keys;
        this.issuer = issuer;
        this.now = now;
    }

    record Receipt(String id, String jws) {}

    /** Writes the next entry. The caller holds the lock on the consent. */
    Receipt add(Connection c, String handle, String type, ObjectNode facts) throws SQLException {
        record Head(int seq, String id) {}
        Head h = Sql.one(c, r -> new Head(r.getInt(1), r.getString(2)), "SELECT seq, head FROM aa_consent WHERE handle = ? FOR UPDATE", handle);
        int seq = h.seq() + 1;
        ObjectNode p = Jwk.JSON.createObjectNode().put("iss", issuer).put("type", type).put("consent", handle).put("seq", seq);
        if (h.id() != null) p.put("prev", h.id());
        p.put("at", now.getAsLong()).put("simulated_tee", true).setAll(facts);
        String jws = Jws.sign(Jwk.JSON.createObjectNode().put("typ", "aa-receipt+jwt"), p, keys.signer()), id = B64.sha256b64(jws);
        Sql.run(c, "INSERT INTO aa_receipt (handle, seq, id, jws) VALUES (?,?,?,?)", handle, seq, id, jws);
        Sql.run(c, "UPDATE aa_consent SET seq = ?, head = ? WHERE handle = ?", seq, id, handle);
        return new Receipt(id, jws);
    }

    static List<String> chain(Connection c, String handle) throws SQLException {
        return Sql.all(c, r -> r.getString(1), "SELECT jws FROM aa_receipt WHERE handle = ? ORDER BY seq", handle);
    }

    /** The end of the chain, signed, so that a reader who is given fewer entries notices. */
    String head(String handle, List<String> chain) {
        ObjectNode p = Jwk.JSON.createObjectNode().put("iss", issuer).put("consent", handle).put("seq", chain.size()).put("at", now.getAsLong());
        if (!chain.isEmpty()) p.put("head", B64.sha256b64(chain.get(chain.size() - 1)));
        return Jws.sign(Jwk.JSON.createObjectNode().put("typ", "aa-receipt-head+jwt"), p, keys.signer());
    }

    /**
     * The entries' payloads, when {@code chain} is whole: every signature is the enclave's, all are for one consent, the
     * numbers run from 1 without a gap, each entry names the one before it, and the last is the one {@code head} names.
     * IllegalArgumentException otherwise.
     */
    public static List<JsonNode> verify(List<String> chain, String head, PublicKey key) {
        JsonNode end = Jws.verify(head, key).payload();
        String handle = end.path("consent").asText(), prev = null;
        List<JsonNode> out = new java.util.ArrayList<>();
        for (String jws : chain) {
            int seq = out.size() + 1;
            Jws.Parsed p = Jws.verify(jws, key);
            JsonNode b = p.payload();
            if (!"aa-receipt+jwt".equals(p.header().path("typ").asText())) throw new IllegalArgumentException("entry " + seq + ": not a receipt");
            if (!handle.equals(b.path("consent").asText())) throw new IllegalArgumentException("entry " + seq + ": of another consent");
            if (b.path("seq").asInt() != seq) throw new IllegalArgumentException("entry " + seq + " is missing");
            if (!java.util.Objects.equals(prev, b.path("prev").asText(null))) throw new IllegalArgumentException("entry " + seq + " does not follow the one before it");
            prev = B64.sha256b64(jws);
            out.add(b);
        }
        if (end.path("seq").asInt(-1) != out.size() || !java.util.Objects.equals(prev, end.path("head").asText(null))) throw new IllegalArgumentException("the last entries are missing");
        return out;
    }
}
