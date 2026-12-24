package dev.difme.aa.core;

import com.fasterxml.jackson.databind.JsonNode;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Jcs;
import dev.difme.vc.jose.Jwk;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/** Statements inside the caller's transaction, and JSON to and from columns. */
final class Sql {
    private Sql() {}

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

    /** base64url SHA-256 of the canonical JSON (RFC 8785): how consents, manifests, arguments and results are named. */
    static String digest(JsonNode n) { return B64.enc(B64.sha256(Jcs.canonicalize(n).getBytes(StandardCharsets.UTF_8))); }

    static boolean has(JsonNode array, String value) {
        for (JsonNode n : array) if (value.equals(n.asText())) return true;
        return false;
    }
}
