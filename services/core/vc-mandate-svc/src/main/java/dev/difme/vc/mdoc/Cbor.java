package dev.difme.vc.mdoc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.dataformat.cbor.databind.CBORMapper;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * CBOR (RFC 8949) for mso_mdoc. Encoding is written here because ISO 18013-5 needs tags (24: embedded CBOR, 0: tdate)
 * and integer map keys, and each item's exact bytes are digested or signed. Encoding is definite-length with the
 * shortest heads (RFC 8949 §4.2.1); map order is the order given. Decoding goes through Jackson CBOR (Apache-2.0): its
 * tree drops tags (a Tag 24 item reads as its byte string, a tdate as its text) and turns map keys into text.
 */
public final class Cbor {
    private Cbor() {}

    static final CBORMapper MAPPER = new CBORMapper();

    /** A tagged item. */
    public record Tag(long tag, Object value) {}

    /** Tag 24 over the encoding of {@code v}: what mdoc calls "…Bytes". */
    public static Tag embed(Object v) { return new Tag(24, encode(v)); }

    public static byte[] encode(Object v) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        write(o, v);
        return o.toByteArray();
    }

    public static JsonNode decode(byte[] b) {
        try {
            return MAPPER.readTree(b);
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("cbor: unreadable", e);
        }
    }

    private static void write(ByteArrayOutputStream o, Object v) {
        switch (v) {
            case null -> o.write(0xf6);
            case Boolean b -> o.write(b ? 0xf5 : 0xf4);
            case Integer i -> integer(o, i.longValue());
            case Long l -> integer(o, l);
            case String s -> {
                byte[] u = s.getBytes(StandardCharsets.UTF_8);
                head(o, 3, u.length);
                o.writeBytes(u);
            }
            case byte[] b -> {
                head(o, 2, b.length);
                o.writeBytes(b);
            }
            case Tag t -> {
                head(o, 6, t.tag());
                write(o, t.value());
            }
            case List<?> l -> {
                head(o, 4, l.size());
                for (Object e : l) write(o, e);
            }
            case Map<?, ?> m -> {
                head(o, 5, m.size());
                for (var e : m.entrySet()) {
                    write(o, e.getKey());
                    write(o, e.getValue());
                }
            }
            default -> throw new IllegalArgumentException("cbor: cannot encode " + v.getClass().getSimpleName());
        }
    }

    private static void integer(ByteArrayOutputStream o, long n) {
        if (n >= 0) head(o, 0, n);
        else head(o, 1, -1 - n);
    }

    private static void head(ByteArrayOutputStream o, int major, long n) {
        int m = major << 5;
        if (n < 24) o.write(m | (int) n);
        else if (n < 0x100) { o.write(m | 24); o.write((int) n); }
        else if (n < 0x10000) { o.write(m | 25); o.write((int) (n >> 8)); o.write((int) n); }
        else if (n < 0x100000000L) { o.write(m | 26); for (int s = 24; s >= 0; s -= 8) o.write((int) (n >> s)); }
        else { o.write(m | 27); for (int s = 56; s >= 0; s -= 8) o.write((int) (n >> s)); }
    }
}
