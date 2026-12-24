package dev.difme.exchange.svc.task;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Reading a buyer-signed TaskSpec (difme.task.spec.v1): a compact JWS, EdDSA (Ed25519) or ES256, verified with the key
 * registered under the TaskSpec's {@code buyer} SPIFFE ID; then the fields the job machine relies on, as the JSON
 * Schema states them (api/jsonschema/difme.task.spec.v1.json).
 */
final class TaskSpecs {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> FIELDS = Set.of("type", "task_id", "buyer", "open_mandate_id", "objective", "verification", "audit",
            "max_fee_minor", "collateral_bond_minor", "currency", "expires_at", "hooks");
    private static final Set<String> VERIFICATION = Set.of("tier", "kernel_digest", "policy_wasm_digest", "public_tests_digest", "holdout",
            "formal_constraints", "problem_digest", "challenge_window_s");
    static final String CAVEAT = "formal checks show consistency with the encoded spec, not that the spec is complete";

    private TaskSpecs() {}

    /** The payload of a JWS that verifies under the key registered for its buyer; refused (422) otherwise. */
    static Map<String, Object> verified(String jws, Function<String, PublicKey> keys) {
        String[] p = jws == null ? new String[0] : jws.split("\\.", -1);
        if (p.length != 3) throw new TaskMarket.Refused(422, "jws: a compact JWS");
        Map<String, Object> header = json(p[0]);
        Map<String, Object> spec = json(p[1]);
        if (!(spec.get("buyer") instanceof String buyer) || !buyer.matches(TaskMarket.SPIFFE)) throw new TaskMarket.Refused(422, "buyer: a SPIFFE ID");
        PublicKey key = keys.apply(signer(header, buyer));
        if (key == null) throw new TaskMarket.Refused(422, "no key is registered for the buyer " + buyer + (header.containsKey("kid") ? " and kid " + header.get("kid") : ""));
        String alg = String.valueOf(header.get("alg"));
        if (header.containsKey("crit")) throw new TaskMarket.Refused(422, "jws: crit is not supported");
        byte[] input = (p[0] + "." + p[1]).getBytes(StandardCharsets.US_ASCII);
        byte[] sig;
        try {
            sig = Base64.getUrlDecoder().decode(p[2]);
        } catch (IllegalArgumentException e) {
            throw new TaskMarket.Refused(422, "jws: signature not base64url");
        }
        if (!verify(alg, key, input, sig)) throw new TaskMarket.Refused(422, "the TaskSpec is not signed by the buyer's key");
        return spec;
    }

    /**
     * The registered key that must have signed: the buyer's own, or with a {@code kid} the key of a principal the buyer
     * acts for ({@code <buyer>#<kid>}, the RFC 7638 thumbprint; registered only by that buyer, POST /v1/tasks/principals).
     * A delegating buyer such as the bank's facade drafts and submits, but each customer's own device key signs.
     */
    static String signer(Map<String, Object> header, String buyer) {
        Object kid = header.get("kid");
        if (kid == null) return buyer;
        if (!(kid instanceof String k) || !k.matches(THUMBPRINT)) throw new TaskMarket.Refused(422, "jws: kid must be an RFC 7638 thumbprint");
        return buyer + "#" + k;
    }

    /** An RFC 7638 SHA-256 thumbprint in base64url. */
    static final String THUMBPRINT = "[A-Za-z0-9_-]{43}";

    /** The header of a compact JWS (no checks beyond JSON). */
    static Map<String, Object> header(String jws) {
        String[] p = jws == null ? new String[0] : jws.split("\\.", -1);
        if (p.length != 3) throw new TaskMarket.Refused(422, "jws: a compact JWS");
        return json(p[0]);
    }

    /** The payload of a compact JWS, not verified: only to say early what is wrong with it. */
    static Map<String, Object> payload(String jws) {
        String[] p = jws == null ? new String[0] : jws.split("\\.", -1);
        if (p.length != 3) throw new TaskMarket.Refused(422, "jws: a compact JWS");
        return json(p[1]);
    }

    static boolean verify(String alg, PublicKey key, byte[] input, byte[] sig) {
        try {
            Signature s;
            if ("EdDSA".equals(alg) && ("EdDSA".equals(key.getAlgorithm()) || "Ed25519".equals(key.getAlgorithm()))) {
                s = Signature.getInstance("Ed25519");
            } else if ("ES256".equals(alg) && key instanceof ECPublicKey) {
                if (sig.length != 64) return false;
                s = Signature.getInstance("SHA256withECDSA");
                sig = der(sig);
            } else {
                return false;
            }
            s.initVerify(key);
            s.update(input);
            return s.verify(sig);
        } catch (java.security.GeneralSecurityException | IllegalArgumentException e) {
            return false;
        }
    }

    /** JOSE r||s to DER. */
    private static byte[] der(byte[] rs) {
        byte[] r = new BigInteger(1, java.util.Arrays.copyOfRange(rs, 0, 32)).toByteArray();
        byte[] s = new BigInteger(1, java.util.Arrays.copyOfRange(rs, 32, 64)).toByteArray();
        byte[] out = new byte[6 + r.length + s.length];
        out[0] = 0x30;
        out[1] = (byte) (4 + r.length + s.length);
        out[2] = 0x02;
        out[3] = (byte) r.length;
        System.arraycopy(r, 0, out, 4, r.length);
        out[4 + r.length] = 0x02;
        out[5 + r.length] = (byte) s.length;
        System.arraycopy(s, 0, out, 6 + r.length, s.length);
        return out;
    }

    private static Map<String, Object> json(String part) {
        try {
            return JSON.readValue(Base64.getUrlDecoder().decode(part), new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            throw new TaskMarket.Refused(422, "jws: unreadable JSON");
        }
    }

    /** The fields the machine relies on (schema difme.task.spec.v1), and the spec compiler's audit. */
    @SuppressWarnings("unchecked")
    static void check(Map<String, Object> s, long nowSeconds) {
        for (String k : s.keySet()) if (!FIELDS.contains(k)) throw new TaskMarket.Refused(422, "unexpected field " + k);
        req(s, "type", "difme.task.spec.v1".equals(s.get("type")));
        req(s, "task_id", s.get("task_id") instanceof String t && t.matches(TaskMarket.UUID7));
        req(s, "open_mandate_id", s.get("open_mandate_id") instanceof String t && t.matches(TaskMarket.UUID7));
        req(s, "objective", s.get("objective") instanceof String o && !o.isBlank() && o.length() <= 4000);
        req(s, "max_fee_minor", whole(s.get("max_fee_minor")) && ((Number) s.get("max_fee_minor")).longValue() > 0);
        req(s, "collateral_bond_minor", whole(s.get("collateral_bond_minor")) && ((Number) s.get("collateral_bond_minor")).longValue() >= 0);
        req(s, "currency", s.get("currency") instanceof String c && c.matches("[A-Z]{3}"));
        req(s, "expires_at", whole(s.get("expires_at")));
        if (((Number) s.get("expires_at")).longValue() <= nowSeconds) throw new TaskMarket.Refused(422, "expires_at is in the past");
        if (!(s.get("verification") instanceof Map<?, ?> v)) throw new TaskMarket.Refused(422, "verification required");
        for (Object k : v.keySet()) if (!VERIFICATION.contains(String.valueOf(k))) throw new TaskMarket.Refused(422, "verification: unexpected field " + k);
        req(s, "verification.tier", v.get("tier") instanceof Integer t && t >= 1 && t <= 4);
        req(s, "verification.kernel_digest", v.get("kernel_digest") instanceof String d && d.matches(TaskMarket.DIGEST));
        req(s, "verification.problem_digest", v.get("problem_digest") == null || v.get("problem_digest") instanceof String d && d.matches(TaskMarket.SHA256));
        if (s.get("hooks") != null && !(s.get("hooks") instanceof List<?> h && h.stream().allMatch(x -> TaskMarket.HOOKS.contains(String.valueOf(x)))
                && h.size() == Set.copyOf(h).size()))
            throw new TaskMarket.Refused(422, "hooks: distinct values of reputation, compliance");
        // the spec compiler's audit (ADR-038): independent translators agreed, with the caveat shown to the principal
        if (!(s.get("audit") instanceof Map<?, ?> a) || !(a.get("translators_agreed") instanceof Integer n) || n < 2 || !CAVEAT.equals(a.get("caveat")))
            throw new TaskMarket.Refused(422, "audit: the spec compiler's audit is required (at least two translators agreed, with the caveat)");
    }

    private static boolean whole(Object o) { return o instanceof Integer || o instanceof Long; }

    private static void req(Map<String, Object> s, String f, boolean ok) {
        if (!ok) throw new TaskMarket.Refused(422, f + ": missing or invalid");
    }
}
