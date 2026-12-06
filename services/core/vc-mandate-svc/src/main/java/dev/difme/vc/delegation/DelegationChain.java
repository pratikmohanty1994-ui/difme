package dev.difme.vc.delegation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import dev.difme.vc.jose.Signer;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Delegation from the open mandate's agent key to a sub-agent's key, link by link (ADR-034 §3; BoundedDelegationChain in
 * DelegatedMandateLifecycle.tla). Each link is a JWS of {@code typ delegation+jwt} signed by the key it delegates from,
 * naming the open mandate, the next key in {@code cnf.jwk}, an expiry and optionally a lower per-order limit. The
 * first link is signed by the open mandate's {@code cnf} key; the closed mandate must be signed by the last link's key.
 * A link can only narrow: a per-order limit above the one it inherits is refused, never widened.
 */
public final class DelegationChain {
    private DelegationChain() {}

    private static final ObjectMapper JSON = new ObjectMapper();
    public static final String TYP = "delegation+jwt";

    /** The key the closed mandate must verify with, and the per-order limit after every link's narrowing. */
    public record Result(JsonNode signingJwk, long maxOrderMinor, int depth) {}

    /** Thrown when the chain is longer than the open mandate allows (reason chain_too_deep). */
    public static final class TooDeep extends IllegalArgumentException {
        TooDeep(int n, int max) { super("delegation chain of " + n + " links; at most " + max); }
    }

    public static String link(String openMandateId, JsonNode nextJwk, long exp, Long maxOrderMinor, Signer from) {
        ObjectNode p = JSON.createObjectNode().put("mandate_id", openMandateId).put("exp", exp);
        p.putObject("cnf").set("jwk", nextJwk);
        if (maxOrderMinor != null) p.put("max_order_minor", maxOrderMinor);
        return Jws.sign(JSON.createObjectNode().put("typ", TYP), p, from);
    }

    public static Result verify(List<String> links, String openMandateId, JsonNode cnfJwk, long maxOrderMinor, int maxDepth, long now) {
        List<String> ls = links == null ? List.of() : links;
        if (ls.size() > maxDepth) throw new TooDeep(ls.size(), maxDepth);
        JsonNode key = cnfJwk;
        long limit = maxOrderMinor;
        Set<String> seen = new HashSet<>();
        seen.add(Jwk.thumbprint(key));
        for (String l : ls) {
            Jws.Parsed j = Jws.verify(l, Jwk.toKey(key));
            if (!TYP.equals(j.header().path("typ").asText())) throw new IllegalArgumentException("delegation: typ");
            ObjectNode p = j.payload();
            if (!openMandateId.equals(p.path("mandate_id").asText())) throw new IllegalArgumentException("delegation: other mandate");
            if (!p.path("exp").canConvertToLong() || p.path("exp").asLong() < now) throw new IllegalArgumentException("delegation: link expired");
            JsonNode next = p.path("cnf").path("jwk");
            if (!next.isObject()) throw new IllegalArgumentException("delegation: no cnf.jwk");
            Jwk.toKey(next);
            if (!seen.add(Jwk.thumbprint(next))) throw new IllegalArgumentException("delegation: key repeated in chain");
            if (p.has("max_order_minor")) {
                long m = p.path("max_order_minor").asLong(-1);
                if (m < 0 || m > limit) throw new IllegalArgumentException("delegation: a link cannot widen max_order_minor");
                limit = m;
            }
            key = next;
        }
        return new Result(key, limit, ls.size());
    }
}
