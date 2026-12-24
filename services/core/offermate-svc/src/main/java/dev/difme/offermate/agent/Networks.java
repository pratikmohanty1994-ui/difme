package dev.difme.offermate.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The affiliate networks the operator has agreements with (ADR-046): each one's key, and how it words its reports. Every
 * network has its own names for the click, the order and the states, so those are configuration, not code. A report is
 * authenticated by the network's key as a bearer token or {@code key} parameter, or, where the network signs, by an
 * HMAC-SHA256 with that key over the query as sent: then the key itself never travels, and a key sent in its place is refused.
 */
public final class Networks {
    static final Set<String> FIELDS = Set.of("click", "order", "status", "sale", "commission");
    private static final Map<String, String> STATUSES = Map.of("pending", "PENDING", "tracked", "PENDING", "approved", "CONFIRMED", "confirmed", "CONFIRMED",
            "rejected", "REJECTED", "cancelled", "REJECTED", "canceled", "REJECTED");
    private static final Pattern NAME = Pattern.compile("^[a-z0-9-]{2,24}$");
    private static final Pattern PARAM = Pattern.compile("^[A-Za-z0-9_.-]{1,40}$");
    private static final int MIN_KEY = 24;
    private static final String WHERE = "difme.offermate.postback-networks: ";
    private static final ObjectMapper STRICT = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    /**
     * How a network words its reports; everything is optional. {@code params}: our field to its parameter name.
     * {@code columns}: our field to the column of its statement file, where that differs. {@code statuses}: its state to
     * pending, approved or rejected, besides the usual words. {@code signature}: the parameter that carries the signature.
     */
    public record Profile(Map<String, String> params, Map<String, String> columns, Map<String, String> statuses, String signature) {}

    /** A report in our words; {@code state} is null when the network's word for it is unknown. */
    public record Report(String click, String order, String state, String sale, String commission) {}

    private record Network(byte[] key, Map<String, String> params, Map<String, String> columns, Map<String, String> states, String signature) {}

    private final Map<String, Network> networks = new HashMap<>();

    /** {@code keys}: "network=key,…"; {@code profiles}: JSON, {"network": {@link Profile}}, for those that need one. */
    public Networks(String keys, String profiles) {
        Map<String, Profile> worded;
        try {
            worded = profiles.isBlank() ? Map.of() : STRICT.readValue(profiles, new TypeReference<Map<String, Profile>>() {});
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalArgumentException(WHERE + e.getOriginalMessage());
        }
        for (String part : keys.split(",")) {
            if (part.isBlank()) continue;
            int eq = part.indexOf('=');
            String name = eq < 1 ? "" : part.substring(0, eq).strip(), key = eq < 0 ? "" : part.substring(eq + 1).strip();
            if (!NAME.matcher(name).matches() || key.length() < MIN_KEY)
                throw new IllegalArgumentException("difme.offermate.postback-keys: network=key, a key of at least " + MIN_KEY + " characters");
            networks.put(name, network(name, key, worded.get(name)));
        }
        for (String n : worded.keySet()) if (!networks.containsKey(n)) throw new IllegalArgumentException(WHERE + n + " has no key");
    }

    private static Network network(String name, String key, Profile p) {
        Map<String, String> params = new HashMap<>(), states = new HashMap<>(STATUSES);
        for (String f : FIELDS) params.put(f, f);
        Map<String, String> columns = new HashMap<>();
        if (p != null) {
            rename(name, params, p.params());
            columns.putAll(params);
            rename(name, columns, p.columns());
            if (p.statuses() != null) p.statuses().forEach((theirs, ours) -> {
                String state = ours == null ? null : STATUSES.get(ours);
                if (state == null) throw new IllegalArgumentException(WHERE + name + ": status " + theirs + " means pending, approved or rejected");
                states.put(theirs.toLowerCase(Locale.ROOT), state);
            });
        }
        String signature = p == null ? null : p.signature();
        if (signature != null && (!PARAM.matcher(signature).matches() || params.containsValue(signature)))
            throw new IllegalArgumentException(WHERE + name + ": signature is a parameter of its own");
        return new Network(key.getBytes(StandardCharsets.UTF_8), Map.copyOf(params), columns.isEmpty() ? Map.copyOf(params) : Map.copyOf(columns), Map.copyOf(states), signature);
    }

    private static void rename(String network, Map<String, String> names, Map<String, String> with) {
        if (with != null) names.putAll(with);
        if (!names.keySet().equals(FIELDS) || names.values().stream().anyMatch(n -> n == null || n.isBlank() || n.length() > 40) || Set.copyOf(names.values()).size() != FIELDS.size())
            throw new IllegalArgumentException(WHERE + network + ": click, order, status, sale and commission each have a name of their own");
    }

    /** Checks who sent a postback and reads it. {@code query}: as it arrived, since that is what is signed. */
    public Report postback(String network, String query, String bearer) {
        Network n = networks.get(network);
        if (n == null) throw denied();
        Map<String, String> q = new HashMap<>();
        List<String> signed = new ArrayList<>();
        for (String part : (query == null ? "" : query).split("&")) {
            if (part.isEmpty()) continue;
            int eq = part.indexOf('=');
            String name = decode(eq < 0 ? part : part.substring(0, eq));
            if (q.putIfAbsent(name, decode(eq < 0 ? "" : part.substring(eq + 1))) != null) throw new Problem(422, "A value is given twice: " + name);
            if (!name.equals(n.signature())) signed.add(part);
        }
        boolean known = n.signature() != null ? same(hmac(n.key(), String.join("&", signed)), q.get(n.signature())) : same(n.key(), bearer != null ? bearer : q.get("key"));
        if (!known) throw denied();
        return read(n, n.params(), q);
    }

    /** The lines of a network's statement (CSV with a heading), in our words. */
    public List<Report> statement(String network, String csv) {
        Network n = networks.get(network);
        if (n == null) throw new Problem(404, "No such network: it needs a key first.");
        List<List<String>> rows = Csv.rows(csv);
        if (rows.isEmpty()) throw new Problem(422, "The statement is empty.");
        List<String> heading = rows.get(0).stream().map(String::strip).toList();
        List<String> missing = n.columns().values().stream().filter(c -> !heading.contains(c)).sorted().toList();
        if (!missing.isEmpty()) throw new Problem(422, "The statement has no column " + String.join(", ", missing) + ".");
        List<Report> out = new ArrayList<>();
        for (List<String> row : rows.subList(1, rows.size())) {
            Map<String, String> line = new HashMap<>();
            for (int i = 0; i < Math.min(row.size(), heading.size()); i++) line.putIfAbsent(heading.get(i), row.get(i).strip());
            Report r = read(n, n.columns(), line);
            out.add(new Report(r.click(), r.order(), r.state(), plain(r.sale()), plain(r.commission())));
        }
        return out;
    }

    private static Report read(Network n, Map<String, String> names, Map<String, String> from) {
        String status = from.get(names.get("status"));
        return new Report(from.get(names.get("click")), from.get(names.get("order")), status == null ? null : n.states().get(status.toLowerCase(Locale.ROOT)),
                from.get(names.get("sale")), from.get(names.get("commission")));
    }

    /** "₹ 1,499.50" as people's files write it. */
    private static String plain(String amount) {
        return amount == null ? null : amount.replaceFirst("^(₹|INR|Rs\\.?)\\s*", "").replace(",", "");
    }

    private static Problem denied() {
        return new Problem(401, "Unknown network or key.");
    }

    private static boolean same(byte[] want, String given) {
        return given != null && MessageDigest.isEqual(want, given.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] hmac(byte[] key, String text) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(text.getBytes(StandardCharsets.UTF_8))).getBytes(StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String decode(String s) {
        try {
            return URLDecoder.decode(s, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new Problem(422, "The query is not a valid one.");
        }
    }
}
