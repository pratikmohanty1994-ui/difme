package dev.difme.vc.api;

import com.fasterxml.jackson.databind.JsonNode;
import dev.difme.vc.jose.Form;
import dev.difme.vc.ovse.Oid4vp;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Map;
import java.util.Set;

/**
 * OpenID4VP 1.0 (ADR-039, tag oid4vp): relying parties inside DIFME create a request and collect its outcome
 * ({@code /v1/oid4vp/requests}, mesh-internal); holder wallets fetch the signed request ({@code /oid4vp/request}), check
 * it under the platform's DID document ({@code /.well-known/did.json}) and answer at the Response URI
 * ({@code /oid4vp/response}), all routed on vc.difme.local.
 */
@Path("/")
@Produces(MediaType.APPLICATION_JSON)
public class Oid4vpResource {
    @Inject Oid4vp oid4vp;
    @Inject Idempotency idem;

    @POST
    @Path("v1/oid4vp/requests")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response create(@HeaderParam("Idempotency-Key") String key, String body) {
        return idem.run(key, "oid4vp-request", body, () -> MandateResource.handle(() -> {
            JsonNode b = MandateResource.body(body);
            JsonNode ru = b.path("redirect_uri");
            return Response.status(201).entity(oid4vp.create(MandateResource.text(b, "purpose"), ru.isTextual() ? ru.asText() : null)).build();
        }));
    }

    @GET
    @Path("v1/oid4vp/requests/{id}")
    public Response result(@PathParam("id") String id, @QueryParam("response_code") String code) {
        if (!id.matches(OvseResource.ID)) return Problems.of(404, "unknown request");
        return MandateResource.handle(() -> Response.ok(oid4vp.result(id, code)).build());
    }

    /** The platform's did:web document: the key its presentation requests are signed with. */
    @GET
    @Path(".well-known/did.json")
    public Response did() {
        try {
            return Response.ok(oid4vp.didDocument()).header("Cache-Control", "max-age=300").build();
        } catch (IllegalStateException e) {
            return Problems.of(503, "request key unavailable");
        }
    }

    /** The signed request a link points at (OpenID4VP section 5, RFC 9101 request_uri). */
    @GET
    @Path("oid4vp/request/{id}")
    @Produces({Oid4vp.REQUEST_MEDIA_TYPE, MediaType.APPLICATION_JSON})
    public Response request(@PathParam("id") String id) {
        if (!id.matches(OvseResource.ID)) return error(404, "invalid_request", "unknown request");
        try {
            return Response.ok(oid4vp.requestObject(id), Oid4vp.REQUEST_MEDIA_TYPE).header("Cache-Control", "no-store").build();
        } catch (Oid4vp.WalletError e) {
            return error(e.status, e.error, e.getMessage());
        }
    }

    /** The wallet's direct_post (OpenID4VP 8.2): form-encoded, answered with JSON or an OAuth-style error. */
    @POST
    @Path("oid4vp/response/{id}")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public Response respond(@PathParam("id") String id, String body) {
        if (!id.matches(OvseResource.ID)) return error(404, "invalid_request", "unknown request");
        Map<String, String> f;
        try {
            f = form(body);
        } catch (IllegalArgumentException e) {
            return error(400, "invalid_request", e.getMessage());
        }
        try {
            return Response.ok(oid4vp.respond(id, f)).build();
        } catch (Oid4vp.WalletError e) {
            return error(e.status, e.error, e.getMessage());
        }
    }

    static Map<String, String> form(String body) {
        return Form.parse(body, Set.of("vp_token", "state", "error", "error_description"), 256 * 1024);
    }

    private static Response error(int status, String error, String description) {
        var n = dev.difme.vc.jose.Jwk.JSON.createObjectNode().put("error", error);
        if (description != null) n.put("error_description", description);
        return Response.status(status).type(MediaType.APPLICATION_JSON).entity(n).build();
    }
}
