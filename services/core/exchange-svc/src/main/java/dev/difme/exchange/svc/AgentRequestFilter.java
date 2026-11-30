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
 * unknown, at most once a minute.
 */
@Provider
public class AgentRequestFilter implements ContainerRequestFilter {
    private static final Logger LOG = Logger.getLogger(AgentRequestFilter.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    @ConfigProperty(name = "difme.agents.key-directory", defaultValue = "http://scheme-sim.rails.svc:8080/.well-known/http-message-signatures-directory")
    String directoryUrl;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final Map<String, AgentSignatures.AgentKey> keys = new ConcurrentHashMap<>();
    private volatile long fetchedAt;
    private AgentSignatures signatures;

    @PostConstruct
    void init() { signatures = new AgentSignatures(this::key); }

    Optional<AgentSignatures.AgentKey> key(String kid) {
        AgentSignatures.AgentKey k = keys.get(kid);
        if (k == null && System.currentTimeMillis() - fetchedAt > 60_000) {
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
            for (JsonNode k : JSON.readTree(r.body()).path("keys")) {
                if (!"OKP".equals(k.path("kty").asText()) || !"Ed25519".equals(k.path("crv").asText())) continue;
                keys.put(k.path("kid").asText(), new AgentSignatures.AgentKey(k.path("agentId").asText(),
                        Base64.getUrlDecoder().decode(k.path("x").asText())));
            }
        } catch (Exception e) {
            LOG.warnf("agent key directory unreachable: %s", e.getMessage());
        }
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        MultivaluedMap<String, String> in = ctx.getHeaders();
        if (!in.containsKey("Signature-Input")) return;
        Map<String, String> h = new HashMap<>();
        in.forEach((name, values) -> h.put(name.toLowerCase(java.util.Locale.ROOT), String.join(", ", values)));
        URI u = ctx.getUriInfo().getRequestUri();
        String authority = Optional.ofNullable(in.getFirst("Host")).orElse(u.getAuthority());
        var res = signatures.verify(ctx.getMethod(), authority, u.getRawPath(), h, System.currentTimeMillis() / 1000);
        if (!res.ok()) {
            LOG.infof("agent request refused: %s %s: %s", ctx.getMethod(), u.getRawPath(), res.reason());
            ctx.abortWith(Response.status(401).entity(Map.of("error", "agent signature: " + res.reason())).build());
            return;
        }
        ctx.setProperty("difme.agent", res.agentId());
        LOG.infof("agent request verified: %s %s by %s (%s)", ctx.getMethod(), u.getRawPath(), res.agentId(), res.tag());
    }
}
