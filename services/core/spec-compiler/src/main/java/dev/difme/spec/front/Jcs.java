package dev.difme.spec.front;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * RFC 8785 (JCS) for the documents this service writes: objects, arrays, strings, booleans and integers. Members are
 * sorted by their names' UTF-16 code units and strings escaped as ECMAScript's JSON.stringify does. Numbers here are
 * always integers within ±(2⁵³ − 1), whose ECMAScript form is their decimal digits; anything else is refused rather
 * than given a form another implementation might not share.
 */
public final class Jcs {
    static final long MAX_SAFE = (1L << 53) - 1;

    private Jcs() {}

    public static String canonicalize(Object o) {
        StringBuilder b = new StringBuilder();
        write(o, b);
        return b.toString();
    }

    private static void write(Object o, StringBuilder b) {
        switch (o) {
            case null -> b.append("null");
            case Boolean v -> b.append(v);
            case Integer v -> b.append(v);
            case Long v -> {
                if (Math.abs(v) > MAX_SAFE) throw new IllegalArgumentException("integer outside the IEEE 754 safe range: " + v);
                b.append(v);
            }
            case String s -> string(s, b);
            case Map<?, ?> m -> {
                List<String> keys = new ArrayList<>();
                for (Object k : m.keySet()) keys.add((String) k);
                keys.sort(null); // String.compareTo orders by UTF-16 code units, as RFC 8785 §3.2.3 requires
                b.append('{');
                for (int i = 0; i < keys.size(); i++) {
                    if (i > 0) b.append(',');
                    string(keys.get(i), b);
                    b.append(':');
                    write(m.get(keys.get(i)), b);
                }
                b.append('}');
            }
            case List<?> l -> {
                b.append('[');
                for (int i = 0; i < l.size(); i++) {
                    if (i > 0) b.append(',');
                    write(l.get(i), b);
                }
                b.append(']');
            }
            default -> throw new IllegalArgumentException("not a JCS value here: " + o.getClass().getSimpleName());
        }
    }

    private static void string(String s, StringBuilder b) {
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\b' -> b.append("\\b");
                case '\f' -> b.append("\\f");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else if (Character.isHighSurrogate(c) && i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))) b.append(c).append(s.charAt(++i));
                    else if (Character.isSurrogate(c)) throw new IllegalArgumentException("a lone surrogate is not Unicode text (RFC 8785 §3.2.2.2)");
                    else b.append(c);
                }
            }
        }
        b.append('"');
    }
}
