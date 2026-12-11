package dev.difme.vc.api;

import com.fasterxml.jackson.databind.JsonNode;
import dev.difme.vc.ovse.Ovse;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

/** OVSE endpoints of api/openapi/vc-mandate.openapi.yaml (tag ovse). */
@Path("/v1/ovse")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class OvseResource {
    static final String ID = "^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$";
    @Inject Ovse ovse;
    @Inject Idempotency idem;

    @POST
    @Path("/presentations")
    public Response verify(@HeaderParam("Idempotency-Key") String key, String body) {
        return idem.run(key, "ovse", body, () -> MandateResource.handle(() -> {
            JsonNode b = MandateResource.body(body);
            return Response.ok(ovse.verify(MandateResource.text(b, "format"), MandateResource.text(b, "presentation"),
                    MandateResource.text(b, "purpose"), MandateResource.text(b, "nonce"))).build();
        }), OvseResource::withoutClaims);
    }

    /** What the idempotency store keeps of a verification: everything but the claims (a replay answers with none). */
    static String withoutClaims(String response) {
        try {
            var n = (com.fasterxml.jackson.databind.node.ObjectNode) dev.difme.vc.jose.Jwk.JSON.readTree(response);
            n.putObject("claims");
            n.put("replayed", true);
            return n.toString();
        } catch (java.io.IOException | ClassCastException e) {
            return "{}";
        }
    }

    @DELETE
    @Path("/consents/{id}")
    public Response withdraw(@PathParam("id") String id, @HeaderParam("Idempotency-Key") String key) {
        if (!id.matches(ID)) return Problems.of(404, "no consent " + id);
        return idem.run(key, "ovse-withdraw:" + id, "", () -> MandateResource.handle(() -> Response.ok(ovse.withdraw(id)).build()));
    }

    /** The signed deletion receipt of a consent that was withdrawn or deleted when its retention ended. */
    @GET
    @Path("/consents/{id}/deletion")
    public Response deletion(@PathParam("id") String id) {
        if (!id.matches(ID)) return Problems.of(404, "no deletion for " + id);
        return MandateResource.handle(() -> Response.ok(ovse.deletion(id)).build());
    }

}
