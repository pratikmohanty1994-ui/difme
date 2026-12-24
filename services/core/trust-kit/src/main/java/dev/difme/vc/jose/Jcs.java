package dev.difme.vc.jose;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * JSON Canonicalization Scheme, RFC 8785: object members sorted by their names' UTF-16 code units, no whitespace,
 * strings escaped as ECMAScript JSON.stringify does, numbers serialised as ECMAScript Number.prototype.toString does
 * (IEEE 754 double). Used for the digests mandates are bound by (open_mandate_digest, the eSign InputHash).
 */
public final class Jcs {
    private Jcs() {}

    public static String canonicalize(JsonNode n) {
        StringBuilder b = new StringBuilder();
        write(n, b);
        return b.toString();
    }

    private static void write(JsonNode n, StringBuilder b) {
        if (n == null || n.isNull() || n.isMissingNode()) { b.append("null"); return; }
        if (n.isBoolean()) { b.append(n.booleanValue()); return; }
        if (n.isNumber()) { b.append(number(n.doubleValue())); return; }
        if (n.isTextual()) { string(n.textValue(), b); return; }
        if (n.isArray()) {
            b.append('[');
            for (int i = 0; i < n.size(); i++) { if (i > 0) b.append(','); write(n.get(i), b); }
            b.append(']');
            return;
        }
        List<String> names = new ArrayList<>();
        for (Iterator<String> it = n.fieldNames(); it.hasNext(); ) names.add(it.next());
        names.sort(Jcs::utf16Compare);
        b.append('{');
        for (int i = 0; i < names.size(); i++) {
            if (i > 0) b.append(',');
            string(names.get(i), b);
            b.append(':');
            write(n.get(names.get(i)), b);
        }
        b.append('}');
    }

    /** Java's String.compareTo already compares UTF-16 code units, which is what RFC 8785 §3.2.3 asks for. */
    private static int utf16Compare(String a, String c) { return a.compareTo(c); }

    static void string(String s, StringBuilder b) {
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
                    else b.append(c);
                }
            }
        }
        b.append('"');
    }

    /** ECMAScript Number::toString for a finite double (RFC 8785 §3.2.2.3). */
    static String number(double d) {
        if (Double.isNaN(d) || Double.isInfinite(d)) throw new IllegalArgumentException("JCS: NaN and Infinity are not JSON");
        if (d == 0) return "0";                                   // also -0
        String sign = d < 0 ? "-" : "";
        double a = Math.abs(d);
        // the fewest significant digits that round-trip, and of those the closest to the exact value (ECMAScript 7.1.12.1;
        // Double.toString keeps at least two digits, e.g. 4.9E-324 where ECMAScript writes 5e-324)
        BigDecimal exact = new BigDecimal(a), bd = null;
        for (int p = 1; p <= 17 && bd == null; p++) {
            BigDecimal c = exact.round(new java.math.MathContext(p, java.math.RoundingMode.HALF_EVEN));
            if (c.doubleValue() == a) bd = c.stripTrailingZeros();
        }
        String digits = bd.unscaledValue().toString();
        int k = digits.length();
        int n = k - bd.scale();                                   // the decimal exponent: value = 0.digits × 10^n
        StringBuilder r = new StringBuilder(sign);
        if (k <= n && n <= 21) {
            r.append(digits).append("0".repeat(n - k));
        } else if (0 < n && n <= 21) {
            r.append(digits, 0, n).append('.').append(digits, n, k);
        } else if (-6 < n && n <= 0) {
            r.append("0.").append("0".repeat(-n)).append(digits);
        } else {
            int e = n - 1;
            r.append(digits.charAt(0));
            if (k > 1) r.append('.').append(digits, 1, k);
            r.append('e').append(e >= 0 ? "+" : "-").append(Math.abs(e));
        }
        return r.toString();
    }
}
