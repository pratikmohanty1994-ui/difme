package dev.difme.exchange.svc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.difme.exchange.rails.agent.AgentSignatures;
import jakarta.annotation.PostConstruct;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The exchange as a merchant verifying AI agents (ADR-030 step 5): a request carrying an RFC 9421 signature
 * (Signature-Input) must verify against the agent registry's key directory, or it is refused with 401; a verified one
 * is marked with the agent's id (request property {@code difme.agent}). Requests without a signature (people, apps) pass
 * unchanged. The key directory is the card network's agent registry (scheme simulator), refreshed when a keyid is
 * unknown (at most every 5 s) and when what is held is older than 10 s, so a pause or revocation in the registry is
 * honoured within 10 s (403 with the code). The body is read to check Content-Digest and put back.
 */
@Provider
public class AgentRequestFilter implements ContainerRequestFilter {
    private static final Logger LOG = Logger.getLogger(AgentRequestFilter.class);
    /** Request properties of a verified request: the agent's id, and the Ed25519 key (32 bytes) that signed it. */
    public static final String AGENT = "difme.agent", KEY = "difme.agent.key";
    private static final ObjectMapper JSON = new ObjectMapper();

    @ConfigProperty(name = "difme.agents.key-directory", defaultValue = "http://scheme-sim.card-network.svc:8080/.well-known/http-message-signatures-directory")
    String directoryUrl;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final Map<String, AgentSignatures.AgentKey> keys = new ConcurrentHashMap<>();
    private volatile long fetchedAt;
    private AgentSignatures signatures;

    @PostConstruct
    void init() { signatures = new AgentSignatures(this::key); }

    Optional<AgentSignatures.AgentKey> key(String kid) {
        AgentSignatures.AgentKey k = keys.get(kid);
        long age = System.currentTimeMillis() - fetchedAt;
        if ((k == null && age > 5_000) || (k != null && age > 10_000)) {
            refresh();
            k = keys.get(kid);
        }
        return Optional.ofNullable(k);
    }

    synchronized void refresh() {
        fetchedAt = System.currentTimeMillis();
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(directoryUrl)).timeout(Duration.ofSeconds(3)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) { LOG.warnf("agent key directory: HTTP %d", r.statusCode()); return; }
            Map<String, AgentSignatures.AgentKey> fresh = new HashMap<>();
            for (JsonNode k : JSON.readTree(r.body()).path("keys")) {
                if (!"OKP".equals(k.path("kty").asText()) || !"Ed25519".equals(k.path("crv").asText())) continue;
                fresh.put(k.path("kid").asText(), new AgentSignatures.AgentKey(k.path("agentId").asText(),
                        Base64.getUrlDecoder().decode(k.path("x").asText()), k.path("status").asText("ACTIVE")));
            }
            keys.keySet().retainAll(fresh.keySet());
            keys.putAll(fresh);
        } catch (Exception e) {
            LOG.warnf("agent key directory unreachable: %s", e.getMessage());
        }
    }

    @Override
    public void filter(ContainerRequestContext ctx) throws java.io.IOException {
        MultivaluedMap<String, String> in = ctx.getHeaders();
        if (!in.containsKey("Signature-Input")) return;
        Map<String, String> h = new HashMap<>();
        in.forEach((name, values) -> h.put(name.toLowerCase(java.util.Locale.ROOT), String.join(", ", values)));
        URI u = ctx.getUriInfo().getRequestUri();
        String authority = Optional.ofNullable(in.getFirst("Host")).orElse(u.getAuthority());
        byte[] body = ctx.hasEntity() ? ctx.getEntityStream().readNBytes(1 << 20) : new byte[0];
        ctx.setEntityStream(new java.io.ByteArrayInputStream(body));
        String scheme = Optional.ofNullable(in.getFirst("X-Forwarded-Proto")).orElse(u.getScheme());
        var res = signatures.verify(ctx.getMethod(), scheme, authority, u.getRawPath(), u.getRawQuery(), h, body, System.currentTimeMillis() / 1000);
        if (!res.ok()) {
            LOG.infof("agent request refused: %s %s: %s %s", ctx.getMethod(), u.getRawPath(), res.code(), res.reason());
            ctx.abortWith(Response.status(res.httpStatus()).entity(Map.of("error", Map.of("code", res.code(), "message", res.reason()))).build());
            return;
        }
        ctx.setProperty(AGENT, res.agentId());
        ctx.setProperty(KEY, res.key());
        LOG.infof("agent request verified: %s %s by %s (%s)", ctx.getMethod(), u.getRawPath(), res.agentId(), res.tag());
    }
}
