package dev.difme.exchange.svc.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.difme.exchange.svc.Exchange;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * The TaskSpec market API (api/openapi/taskspec.openapi.yaml, ADR-036) over {@link TaskMarket}.
 *
 * <p>Who calls: with {@code difme.tasks.require-identity} (the default) the caller's SPIFFE ID comes from the mesh's
 * {@code X-Forwarded-Client-Cert}; a provider may commit, reveal and submit only as itself, and receipts are taken only
 * from the verifier's workload ({@code difme.tasks.verifier-identity}). A forged header can only refuse: the mesh
 * replaces it. Every mutating call needs an {@code Idempotency-Key} (UUIDv7): the same key with the same body is
 * answered from the first call, with another body it is a 409.
 */
@Path("/v1/tasks")
@Produces(MediaType.APPLICATION_JSON)
public class TaskResource {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern URI = Pattern.compile("(?:^|[;,])\\s*URI=\"?(spiffe://[^;,\"]+)");
    private static final Map<String, Replay> REPLAYS = new ConcurrentHashMap<>();

    @Inject Exchange exchange;
    @Inject io.micrometer.core.instrument.MeterRegistry metrics;
    @ConfigProperty(name = "difme.tasks.require-identity", defaultValue = "true") boolean requireIdentity;
    @ConfigProperty(name = "difme.tasks.verifier-identity", defaultValue = "spiffe://difme.local/ns/verifier/sa/verifier") String verifierIdentity;
    /** Buyers that act for principals (the bank's facade): they register each principal's own key and draft for it. */
    @ConfigProperty(name = "difme.tasks.delegating-buyers") java.util.Optional<List<String>> delegatingBuyers;
    /** A provider bids only with an agent card in the identity registry that takes on the TaskSpec's tier. */
    @ConfigProperty(name = "difme.tasks.require-agent-card", defaultValue = "true") boolean requireCard;

    record Replay(String request, int status, Object entity) {}

    /** Appraising a receipt and moving the money (ADR-037: p99 within 400 ms); refused receipts are not counted. */
    private io.micrometer.core.instrument.Timer settle() {
        return io.micrometer.core.instrument.Timer.builder("difme_task_settle")
                .serviceLevelObjectives(java.time.Duration.ofMillis(100), java.time.Duration.ofMillis(400), java.time.Duration.ofSeconds(2)).register(metrics);
    }

    @POST
    public Response open(@HeaderParam("Idempotency-Key") String key, String body) {
        return once(key, "open", body, () -> {
            JsonNode b = body(body);
            String jws = text(b, "jws");
            TaskMarket.View v = tasks().open(jws);
            Object kid = TaskSpecs.header(jws).get("kid");
            if (kid != null) {
                // verified under <buyer>#<kid>: the task belongs to that key's principal
                String principal = exchange.principalOfKey(tasks().spec(v.taskId()).get("buyer") + "#" + kid);
                if (principal != null) exchange.taskOpenedFor(v.taskId(), principal);
            }
            return Response.status(201).entity(v).build();
        });
    }

    /**
     * A delegating buyer registers a principal's own P-256 key (its device key) under {@code <buyer>#<thumbprint>};
     * TaskSpecs the buyer submits with that {@code kid} must be signed by it. Body: {@code {"principal", "jwk"}}, the
     * principal an opaque reference of at most 64 base64url characters. Answers the {@code kid}.
     */
    @POST
    @Path("/principals")
    public Response principal(@HeaderParam("Idempotency-Key") String key, @HeaderParam("X-Forwarded-Client-Cert") String xfcc, String body) {
        return once(key, "principal", body, () -> {
            JsonNode b = body(body);
            String buyer = as(xfcc, b.path("buyer").isTextual() ? b.path("buyer").asText() : null);
            if (buyer == null) throw new TaskMarket.Refused(400, "buyer: required when the mesh identity is not used");
            if (!delegatingBuyers.orElse(List.of()).contains(buyer)) throw new TaskMarket.Refused(403, "only a delegating buyer registers principals' keys");
            String principal = text(b, "principal");
            if (!principal.matches("[A-Za-z0-9_-]{1,64}")) throw new TaskMarket.Refused(400, "principal: 1 to 64 base64url characters");
            JsonNode jwk = b.path("jwk");
            String kid = PrincipalKeys.thumbprint(jwk);
            if (!exchange.registerPrincipalKey(buyer + "#" + kid, PrincipalKeys.publicKey(jwk), principal))
                throw new TaskMarket.Refused(409, "this key is registered for another principal");
            return Response.status(201).entity(Map.of("kid", kid, "principal", principal)).build();
        });
    }

    /** The principal a task was opened for, and the open mandate its TaskSpec names; only its buyer may ask. 404 when the buyer signed the TaskSpec itself. */
    @GET
    @Path("/{id}/principal")
    public Response principalOf(@PathParam("id") String id, @HeaderParam("X-Forwarded-Client-Cert") String xfcc) {
        return run(() -> {
            buyerOnly(id, xfcc);
            String p = exchange.taskPrincipal(id);
            if (p == null) throw new TaskMarket.Refused(404, "task " + id + " was signed by its buyer");
            return Response.ok(Map.of("task_id", id, "principal", p, "open_mandate_id", tasks().spec(id).get("open_mandate_id"))).build();
        });
    }

    /** Tier 2: the key a buyer wraps its holdout key to (ADR-037); public, so no caller identity is needed. */
    @GET
    @Path("/holdout-key")
    public Response holdoutKey() {
        return run(() -> {
            HoldoutKey k = exchange.holdoutKey();
            if (k == null) throw new TaskMarket.Refused(503, "no verifier node is configured");
            return Response.ok(k.get()).header("Cache-Control", "max-age=300").build();
        });
    }

    /** The verifier node's kernels: what a TaskSpec may pin (ADR-037); public, so no caller identity is needed. */
    @GET
    @Path("/kernels")
    public Response kernels() {
        return run(() -> {
            VerifierKernels k = exchange.verifierKernels();
            if (k == null) throw new TaskMarket.Refused(503, "no verifier node is configured");
            return Response.ok(Map.of("kernels", k.get())).build();
        });
    }

    @GET
    @Path("/{id}")
    public Response get(@PathParam("id") String id) {
        return run(() -> Response.ok(tasks().view(id)).build());
    }

    @POST
    @Path("/{id}/bids")
    public Response commit(@PathParam("id") String id, @HeaderParam("Idempotency-Key") String key,
                           @HeaderParam("X-Forwarded-Client-Cert") String xfcc, String body) {
        return once(key, "bid:" + id, body, () -> {
            JsonNode b = body(body);
            String provider = as(xfcc, text(b, "provider"));
            if (requireCard) carded(id, provider);
            tasks().commit(id, provider, text(b, "commitment"));
            return Response.accepted().build();
        });
    }

    /** After the bid window: the bid behind a commitment (not in the first contract; added with the job machine). */
    @POST
    @Path("/{id}/bids/reveal")
    public Response reveal(@PathParam("id") String id, @HeaderParam("Idempotency-Key") String key,
                           @HeaderParam("X-Forwarded-Client-Cert") String xfcc, String body) {
        return once(key, "reveal:" + id, body, () -> {
            JsonNode b = body(body);
            String provider = as(xfcc, text(b, "provider"));
            return Response.ok(tasks().reveal(id, provider, whole(b, "fee_minor"), whole(b, "bond_minor"), text(b, "salt"))).build();
        });
    }

    /** Ranks the revealed bids; the best one is awarded (then the buyer funds it). The buyer calls it: whoever calls ends the reveals. */
    @POST
    @Path("/{id}/award")
    public Response award(@PathParam("id") String id, @HeaderParam("Idempotency-Key") String key, @HeaderParam("X-Forwarded-Client-Cert") String xfcc) {
        return once(key, "award:" + id, "", () -> {
            buyerOnly(id, xfcc);
            return Response.ok(tasks().award(id)).build();
        });
    }

    @POST
    @Path("/{id}/fund")
    public Response fund(@PathParam("id") String id, @HeaderParam("Idempotency-Key") String key,
                         @HeaderParam("X-Forwarded-Client-Cert") String xfcc, String body) {
        return once(key, "fund:" + id, body, () -> {
            buyerOnly(id, xfcc);
            JsonNode b = body(body);
            return Response.ok(tasks().fund(id, whole(b, "expected_max_fee_minor"), text(b, "expected_spec_digest"), text(b, "provider"))).build();
        });
    }

    @POST
    @Path("/{id}/submissions")
    public Response submit(@PathParam("id") String id, @HeaderParam("Idempotency-Key") String key,
                           @HeaderParam("X-Forwarded-Client-Cert") String xfcc, String body) {
        return once(key, "submit:" + id, body, () -> {
            JsonNode b = body(body);
            String provider = as(xfcc, b.path("provider").isTextual() ? b.path("provider").asText() : null);
            if (provider == null) throw new TaskMarket.Refused(403, "no provider identity");
            TaskMarket.View v = tasks().submit(id, provider, text(b, "artifact_digest"), text(b, "artifact_uri"), text(b, "nonce"));
            if (v.state() == TaskMarket.State.SUBMITTED) exchange.taskSubmitted(id);
            return Response.accepted().entity(v).build();
        });
    }

    @POST
    @Path("/{id}/receipts")
    public Response receipt(@PathParam("id") String id, @HeaderParam("Idempotency-Key") String key,
                            @HeaderParam("X-Forwarded-Client-Cert") String xfcc, String body) {
        return once(key, "receipt:" + id, body, () -> {
            if (requireIdentity && !callers(xfcc).contains(verifierIdentity))
                throw new TaskMarket.Refused(403, "receipts are taken only from the verifier's workload");
            JsonNode b = body(body);
            long from = System.nanoTime();
            TaskMarket.View v = tasks().receipt(id, text(b, "receipt_jws"), text(b, "eat"));
            settle().record(System.nanoTime() - from, java.util.concurrent.TimeUnit.NANOSECONDS);
            return Response.ok(v).build();
        });
    }

    /** Anyone, after expires_at; never hookable. */
    @POST
    @Path("/{id}/refund")
    public Response refund(@PathParam("id") String id, @HeaderParam("Idempotency-Key") String key) {
        return once(key, "refund:" + id, "", () -> Response.ok(tasks().expire(id)).build());
    }

    /** The buyer's one review of the provider, after settlement or a slash (reputation registry). */
    @POST
    @Path("/{id}/feedback")
    public Response feedback(@PathParam("id") String id, @HeaderParam("Idempotency-Key") String key,
                             @HeaderParam("X-Forwarded-Client-Cert") String xfcc, String body) {
        return once(key, "feedback:" + id, body, () -> {
            JsonNode b = body(body);
            String reviewer = as(xfcc, b.path("reviewer").isTextual() ? b.path("reviewer").asText() : null);
            if (reviewer == null) throw new TaskMarket.Refused(403, "no reviewer identity");
            JsonNode score = b.path("score");
            if (!score.isIntegralNumber()) throw new TaskMarket.Refused(400, "score: an integer 0 to 100");
            TaskMarket.View v = tasks().view(id);
            Registries.Standing st = registries().review(v, String.valueOf(tasks().spec(id).get("buyer")), reviewer, score.asInt());
            return Response.ok(RegistryResource.reputation(registries().cardOf(st.spiffeId()), st)).build();
        });
    }

    /** Every receipt presented for the task (validation registry). */
    @GET
    @Path("/{id}/validations")
    public Response validations(@PathParam("id") String id) {
        return run(() -> {
            tasks().view(id);
            return Response.ok(registries().validations(id)).build();
        });
    }

    @SuppressWarnings("unchecked")
    private void carded(String id, String provider) {
        Registries.AgentCard c = registries().cardOf(provider);
        if (c == null) throw new TaskMarket.Refused(403, "register an agent card before bidding");
        Object tier = ((Map<String, Object>) tasks().spec(id).get("verification")).get("tier");
        if (!(tier instanceof Number n) || !c.tiers().contains(n.intValue()))
            throw new TaskMarket.Refused(422, "the agent card does not take on verification tier " + tier);
    }

    private Registries registries() {
        Registries r = exchange.registries();
        if (r == null) throw new TaskMarket.Refused(503, "the registries are not enabled");
        return r;
    }

    private TaskMarket tasks() {
        TaskMarket t = exchange.tasks();
        if (t == null) throw new TaskMarket.Refused(503, "the task market is not enabled");
        return t;
    }

    private void buyerOnly(String id, String xfcc) {
        Object buyer = tasks().spec(id).get("buyer");
        if (requireIdentity && !callers(xfcc).contains(String.valueOf(buyer))) throw new TaskMarket.Refused(403, "only the task's buyer may do this");
    }

    /** The caller acting as {@code claimed}: with identity required, only its own SPIFFE ID. */
    String as(String xfcc, String claimed) {
        if (!requireIdentity) return claimed;
        List<String> who = callers(xfcc);
        if (who.isEmpty()) throw new TaskMarket.Refused(403, "no workload identity on the call");
        if (claimed != null && !who.contains(claimed)) throw new TaskMarket.Refused(403, "a provider acts only as itself");
        return claimed != null ? claimed : who.get(0);
    }

    static List<String> callers(String xfcc) {
        List<String> out = new ArrayList<>();
        if (xfcc == null) return out;
        Matcher m = URI.matcher(xfcc);
        while (m.find()) out.add(m.group(1));
        return out;
    }

    static Response once(String key, String op, String body, Supplier<Response> call) {
        if (key == null || !key.matches(TaskMarket.UUID7)) return problem(400, "Idempotency-Key: a UUIDv7 is required");
        String request = op + "\n" + (body == null ? "" : body);
        Replay prior = REPLAYS.get(key);
        if (prior != null) {
            if (!prior.request().equals(request)) return problem(409, "Idempotency-Key reused with another request");
            return Response.status(prior.status()).entity(prior.entity()).build();
        }
        Response r = run(call);
        if (r.getStatus() < 500) REPLAYS.putIfAbsent(key, new Replay(request, r.getStatus(), r.getEntity()));
        if (REPLAYS.size() > 100_000) REPLAYS.clear();   // bounded; the job machine itself is idempotent per transition
        return r;
    }

    static Response run(Supplier<Response> s) {
        try {
            return s.get();
        } catch (TaskMarket.Refused e) {
            return problem(e.status, e.getMessage());
        }
    }

    static Response problem(int status, String title) {
        return Response.status(status).type("application/problem+json")
                .entity(Map.of("type", "about:blank", "title", title, "status", status)).build();
    }

    static JsonNode body(String s) {
        try {
            JsonNode n = s == null || s.isBlank() ? null : JSON.readTree(s);
            if (n == null || !n.isObject()) throw new TaskMarket.Refused(400, "a JSON object is required");
            return n;
        } catch (java.io.IOException e) {
            throw new TaskMarket.Refused(400, "unreadable JSON");
        }
    }

    private static String text(JsonNode b, String f) {
        JsonNode v = b.path(f);
        if (!v.isTextual()) throw new TaskMarket.Refused(400, f + ": a string is required");
        return v.asText();
    }

    private static long whole(JsonNode b, String f) {
        JsonNode v = b.path(f);
        if (!v.isIntegralNumber() || v.asLong() < 0) throw new TaskMarket.Refused(400, f + ": a non-negative integer is required");
        return v.asLong();
    }
}
