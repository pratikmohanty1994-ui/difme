package dev.difme.vc.jose;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * The parameters an endpoint reads from an application/x-www-form-urlencoded body (UTF-8); others are ignored. Parsed
 * here rather than by the framework, whose parser fails on a pair without a name ("=&="): a malformed body is the
 * client's 400, not a server error.
 */
public final class Form {
    private Form() {}

    /** @throws IllegalArgumentException saying what is wrong with the body, for the client to read */
    public static Map<String, String> parse(String body, Set<String> wanted, int maxLength) {
        Map<String, String> f = new HashMap<>();
        if (body == null) return f;
        if (body.length() > maxLength) throw new IllegalArgumentException("body too large");
        for (String pair : body.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            String k = decode(eq < 0 ? pair : pair.substring(0, eq)), v = eq < 0 ? "" : decode(pair.substring(eq + 1));
            if (wanted.contains(k) && f.putIfAbsent(k, v) != null) throw new IllegalArgumentException(k + " appears more than once");
        }
        return f;
    }

    private static String decode(String s) {
        String v;
        try {
            v = URLDecoder.decode(s, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("malformed form encoding");
        }
        if (v.indexOf(0) >= 0) throw new IllegalArgumentException("NUL is not a character of any parameter");   // nor of PostgreSQL's text
        return v;
    }
}
