package dev.difme.exchange.svc.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.difme.exchange.svc.Exchange;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * The identity and reputation registries (api/openapi/taskspec.openapi.yaml, tag registry; ADR-036). An agent registers
 * its own card, as its mesh identity; anyone with tasks:read looks cards and reputations up.
 */
@Path("/v1/registry/agents")
@Produces(MediaType.APPLICATION_JSON)
public class RegistryResource {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Inject Exchange exchange;
    @ConfigProperty(name = "difme.tasks.require-identity", defaultValue = "true") boolean requireIdentity;

    @GET
    public Response list(@QueryParam("tier") Integer tier) {
        return TaskResource.run(() -> Response.ok(registries().agents().stream()
                .filter(c -> tier == null || c.tiers().contains(tier))
                .sorted(Comparator.comparing(Registries.AgentCard::agentId)).toList()).build());
    }

    /** Registers or updates the caller's own card (PUT is idempotent: the same card twice is the same card). */
    @PUT
    @Path("/{agentId}")
    public Response register(@PathParam("agentId") String agentId, @HeaderParam("X-Forwarded-Client-Cert") String xfcc, String body) {
        return TaskResource.run(() -> {
            JsonNode b = TaskResource.body(body);
            Registries.AgentCard in;
            try {
                in = JSON.treeToValue(b, Registries.AgentCard.class);
            } catch (Exception e) {
                throw new TaskMarket.Refused(400, "not an agent card: " + e.getMessage());
            }
            String caller = null;
            if (requireIdentity) {
                List<String> who = TaskResource.callers(xfcc);
                if (who.isEmpty()) throw new TaskMarket.Refused(403, "no workload identity on the call");
                caller = who.contains(in.spiffeId()) ? in.spiffeId() : who.get(0);
            }
            return Response.ok(registries().register(agentId, in, caller)).build();
        });
    }

    @GET
    @Path("/{agentId}")
    public Response get(@PathParam("agentId") String agentId) {
        return TaskResource.run(() -> Response.ok(registries().agent(agentId)).build());
    }

    @GET
    @Path("/{agentId}/reputation")
    public Response reputation(@PathParam("agentId") String agentId) {
        return TaskResource.run(() -> {
            Registries.AgentCard c = registries().agent(agentId);
            return Response.ok(reputation(c, registries().standing(c.spiffeId()))).build();
        });
    }

    /** The contract's Reputation: score in basis points. */
    static Map<String, Object> reputation(Registries.AgentCard c, Registries.Standing s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("agent_id", c == null ? s.spiffeId() : c.agentId());
        m.put("score", Math.round(s.score() * 100));
        m.put("jobs", s.jobs());
        m.put("slashes", s.slashes());
        return m;
    }

    private Registries registries() {
        Registries r = exchange.registries();
        if (r == null) throw new TaskMarket.Refused(503, "the registries are not enabled");
        return r;
    }
}
