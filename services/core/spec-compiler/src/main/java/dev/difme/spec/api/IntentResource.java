package dev.difme.spec.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.difme.spec.front.FrontDoor;
import dev.difme.spec.front.Jcs;
import dev.difme.spec.front.Ports;
import dev.difme.spec.pack.Packs;
import dev.difme.spec.pack.Template;
import dev.difme.spec.store.Intents;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/** {@code POST /v1/intents}, {@code GET /v1/intents/{id}}, {@code GET /v1/templates} (api/openapi/spec-compiler.openapi.yaml). */
@Path("/v1")
@Produces(MediaType.APPLICATION_JSON)
public class IntentResource {
    private static final Logger LOG = Logger.getLogger(IntentResource.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern URI = Pattern.compile("(?:^|[;,])\\s*URI=\"?(spiffe://[^;,\"]+)");
    private static final Set<String> FIELDS = Set.of("intent_id", "open_mandate_id", "objective", "pack", "template", "params",
            "collateral_bond_minor", "expires_at", "buyer");
    static final int MAX_BODY = 64 * 1024;

    @Inject FrontDoor door;
    @Inject Packs packs;
    @ConfigProperty(name = "difme.spec.require-identity", defaultValue = "true") boolean requireIdentity;

    @POST
    @Path("/intents")
    public Response submit(@HeaderParam("X-Forwarded-Client-Cert") String xfcc, String body) {
        try {
            if (body == null || body.length() > MAX_BODY) return problem(400, "a JSON body of at most " + MAX_BODY + " bytes");
            JsonNode b;
            try {
                b = JSON.readTree(body);
            } catch (Exception e) {
                return problem(400, "not JSON");
            }
            if (b == null || !b.isObject()) return problem(400, "a JSON object");
            for (Iterator<String> it = b.fieldNames(); it.hasNext();) {
                String f = it.next();
                if (!FIELDS.contains(f)) return problem(400, "unexpected field " + f);
            }
            String buyer = buyer(xfcc, b.path("buyer").isTextual() ? b.path("buyer").textValue() : null);
            FrontDoor.Intent in = new FrontDoor.Intent(text(b, "intent_id"), text(b, "open_mandate_id"), objective(b), text(b, "pack"),
                    b.hasNonNull("template") ? text(b, "template") : null, params(b), whole(b, "collateral_bond_minor"), whole(b, "expires_at"));
            // the same request in another member order or spacing is the same request
            String canonical;
            try {
                canonical = Jcs.canonicalize(JSON.convertValue(b, Object.class));
            } catch (IllegalArgumentException e) {
                return problem(400, e.getMessage());
            }
            return Response.ok(door.submit(in, buyer, sha256(canonical.getBytes(StandardCharsets.UTF_8)))).build();
        } catch (FrontDoor.Refused e) {
            return problem(e.status, e.getMessage());
        } catch (Ports.Unavailable e) {
            return problem(503, "the route could not be decided: " + e.getMessage());
        } catch (Intents.Conflict e) {
            return problem(409, e.getMessage());
        } catch (dev.difme.spec.store.Db.BadText e) {
            return problem(400, e.getMessage());
        } catch (Exception e) {
            LOG.error("intent failed", e);
            return problem(500, "internal error");
        }
    }

    @GET
    @Path("/intents/{id}")
    public Response history(@PathParam("id") String id) {
        try {
            return Response.ok(Map.of("intent_id", id, "rounds", door.history(id))).build();
        } catch (FrontDoor.Refused e) {
            return problem(e.status, e.getMessage());
        } catch (dev.difme.spec.store.Db.BadText e) {
            return problem(400, e.getMessage());
        }
    }

    /** What can be asked for: in-house packs (by action schema) and market templates (with their parameters). */
    @GET
    @Path("/templates")
    public Response templates() {
        List<Map<String, Object>> inHouse = new ArrayList<>(), market = new ArrayList<>();
        for (Packs.Pack p : packs.all()) {
            if (!p.live()) continue;
            if (p.actionSchema() != null) inHouse.add(Map.of("pack", p.id(), "name", p.name(), "action_schema", p.actionSchema()));
            for (Template t : p.templates().values()) {
                Map<String, Object> params = new LinkedHashMap<>();
                t.params().forEach((k, r) -> params.put(k, Map.of("min", r.min(), "max", r.max(), "description", r.description())));
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("pack", p.id());
                m.put("template", t.id());
                m.put("version", t.version());
                m.put("title", t.title());
                m.put("tier", 1);
                m.put("params", params);
                m.put("degenerate", t.degenerate().stream().map(d -> Map.of("id", d.id(), "description", d.description())).toList());
                market.add(m);
            }
        }
        return Response.ok(Map.of("in_house", inHouse, "market", market, "action_schema_market", FrontDoor.TASK_ACTION)).build();
    }

    // ---- request fields -----------------------------------------------------------------------------------------

    private String buyer(String xfcc, String claimed) {
        if (!requireIdentity) {
            if (claimed == null) throw new FrontDoor.Refused(400, "buyer: required when the mesh identity is not used");
            return claimed;
        }
        List<String> who = new ArrayList<>();
        if (xfcc != null) for (Matcher m = URI.matcher(xfcc); m.find();) who.add(m.group(1));
        if (who.isEmpty()) throw new FrontDoor.Refused(403, "no workload identity on the call");
        if (claimed != null && !who.contains(claimed)) throw new FrontDoor.Refused(403, "a buyer acts only as itself");
        return claimed != null ? claimed : who.get(0);
    }

    private static String text(JsonNode b, String f) {
        JsonNode v = b.path(f);
        if (!v.isTextual() || v.textValue().isBlank() || v.textValue().length() > 255) throw new FrontDoor.Refused(400, f + ": a string");
        return v.textValue();
    }

    /** Shown to the principal and signed with the spec: printable Unicode text, at most 4000 UTF-16 units. */
    private static String objective(JsonNode b) {
        JsonNode v = b.path("objective");
        if (!v.isTextual() || v.textValue().isBlank() || v.textValue().length() > 4000) throw new FrontDoor.Refused(400, "objective: 1 to 4000 characters");
        String s = v.textValue();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean pair = Character.isHighSurrogate(c) && i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1));
            if (pair) i++;
            else if (Character.isSurrogate(c) || Character.isISOControl(c) && c != '\n') throw new FrontDoor.Refused(400, "objective: text only");
        }
        return s;
    }

    private static Map<String, Long> params(JsonNode b) {
        JsonNode p = b.path("params");
        if (p.isMissingNode() || p.isNull()) return Map.of();
        if (!p.isObject() || p.size() > 64) throw new FrontDoor.Refused(400, "params: an object of at most 64 integers");
        Map<String, Long> out = new LinkedHashMap<>();
        for (Iterator<Map.Entry<String, JsonNode>> it = p.fields(); it.hasNext();) {
            Map.Entry<String, JsonNode> e = it.next();
            if (!e.getValue().isIntegralNumber() || !e.getValue().canConvertToLong()) throw new FrontDoor.Refused(400, "params." + e.getKey() + ": an integer");
            out.put(e.getKey(), e.getValue().longValue());
        }
        return out;
    }

    private static long whole(JsonNode b, String f) {
        JsonNode v = b.path(f);
        if (!v.isIntegralNumber() || !v.canConvertToLong()) throw new FrontDoor.Refused(400, f + ": an integer");
        return v.longValue();
    }

    private static String sha256(byte[] b) throws Exception {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(b));
    }

    static Response problem(int status, String title) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("type", "about:blank");
        p.put("title", title);
        p.put("status", status);
        return Response.status(status).type("application/problem+json").entity(p).build();
    }
}
