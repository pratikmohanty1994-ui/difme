package dev.difme.vc.ovse;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.regex.Pattern;

/**
 * ADR-034 §8: nothing that could be a 12-digit Aadhaar number (first digit 2-9, optional space or hyphen after each
 * group of four) leaves or enters DIFME's stores, logs or topics. The same pattern as {@code noAadhaarNumber} in
 * api/jsonschema/defs.v1.json and the Semgrep rule in policies/semgrep/aadhaar.yaml.
 */
public final class AadhaarGuard {
    private AadhaarGuard() {}

    public static final Pattern PATTERN = Pattern.compile("(^|\\D)[2-9]\\d{3}[ -]?\\d{4}[ -]?\\d{4}(\\D|$)");

    public static boolean matches(CharSequence s) { return s != null && PATTERN.matcher(s).find(); }

    /** True when any string anywhere in {@code n} (values and field names) matches. */
    public static boolean matches(JsonNode n) {
        if (n == null) return false;
        if (n.isTextual()) return matches(n.asText());
        if (n.isNumber()) return matches(n.asText());
        for (var it = n.fieldNames(); it.hasNext(); ) if (matches(it.next())) return true;
        for (JsonNode c : n) if (matches(c)) return true;
        return false;
    }
}
