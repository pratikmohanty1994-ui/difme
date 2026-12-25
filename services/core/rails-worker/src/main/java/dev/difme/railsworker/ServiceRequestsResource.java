package dev.difme.railsworker;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

/**
 * Service requests from the open-finance gateway (ADR-040). Not under /bank/v1, which the edge routes for the bank app:
 * the mesh lets only the gateway's own identity call this, as it is the one that checked the grant and the customer's yes.
 */
@Path("/internal/bank/service-requests")
@Produces(MediaType.APPLICATION_JSON)
@Singleton
public class ServiceRequestsResource {
    @Inject BankResource bank;

    @PUT @Path("/{id}") @Consumes(MediaType.APPLICATION_JSON)
    public Response put(@HeaderParam("X-Difme-Account") String account, @PathParam("id") String id, JsonNode b) {
        if (b == null || !b.path("request").isObject()) return BankResource.error(400, "invalid_request", "verb, request and grant_id are required");
        return bank.run(account, x -> bank.services().handle(account, id, b.path("verb").asText(null), b.get("request"), b.path("grant_id").asText(null),
                b.path("confirmation").asText(null)));
    }
}
