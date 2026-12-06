package dev.difme.vc.api;

import com.fasterxml.jackson.databind.JsonNode;
import dev.difme.vc.issuer.Oid4vci;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.mandate.Mandates;
import dev.difme.vc.status.StatusList;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.function.Supplier;

/**
 * OpenID4VCI 1.0 endpoints for wallets (pre-authorized code flow, the issuer as its own authorization server), and the
 * internal offer API DIFME flows use ({@code /v1/issuer/...}, admitted by the mesh only from platform workloads).
 */
@Path("/")
@Produces(MediaType.APPLICATION_JSON)
public class Oid4vciResource {
    private static final String ID = "[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}";
    @Inject Oid4vci vci;
    @Inject Idempotency idem;
    @Inject dev.difme.vc.hsm.HsmSigner platform;

    /**
     * SD-JWT VC issuer metadata ({@code /.well-known/jwt-vc-issuer}): the issuer and its public keys inline, so wallets
     * and verifiers check credentials and status list tokens. The key comes from the security module's certificate.
     */
    @GET
    @Path(".well-known/jwt-vc-issuer")
    public Response jwtVcIssuer() {
        try {
            com.fasterxml.jackson.databind.node.ObjectNode k = Jwk.fromKey(platform.publicKey()).put("kid", platform.kid()).put("alg", platform.alg()).put("use", "sig");
            com.fasterxml.jackson.databind.node.ObjectNode o = Jwk.JSON.createObjectNode().put("issuer", vci.issuer());
            o.putObject("jwks").putArray("keys").add(k);
            return Response.ok(o.toString()).header("Cache-Control", "max-age=300").build();
        } catch (IllegalStateException e) {
            return Problems.of(503, "issuer key unavailable");
        }
    }

    @GET
    @Path(".well-known/openid-credential-issuer")
    public Response metadata() { return Response.ok(vci.metadata().toString()).build(); }

    @GET
    @Path(".well-known/oauth-authorization-server")
    public Response asMetadata() { return Response.ok(vci.authorizationServerMetadata().toString()).build(); }

    @GET
    @Path("oid4vci/offers/{id}")
    public Response offer(@PathParam("id") String id) {
        if (!id.matches(ID)) return Problems.of(404, "no open offer " + id);
        return MandateResource.handle(() -> Response.ok(vci.offer(id).toString()).header("Cache-Control", "no-store").build());
    }

    @POST
    @Path("oid4vci/token")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public Response token(@FormParam("grant_type") String grant, @FormParam("pre-authorized_code") String code, @FormParam("tx_code") String tx) {
        return oauth(() -> Response.ok(vci.token(grant, code, tx).toString()).header("Cache-Control", "no-store").build());
    }

    @POST
    @Path("oid4vci/nonce")
    public Response nonce() {
        return Response.ok(Jwk.JSON.createObjectNode().put("c_nonce", vci.nonce()).toString()).header("Cache-Control", "no-store").build();
    }

    @POST
    @Path("oid4vci/credential")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response credential(@HeaderParam("Authorization") String auth, String body) {
        return oauth(() -> {
            Oid4vci.Answer a = vci.credential(bearer(auth), json(body));
            return Response.status(a.status()).entity(a.body().toString()).header("Cache-Control", "no-store").build();
        });
    }

    @POST
    @Path("oid4vci/deferred")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response deferred(@HeaderParam("Authorization") String auth, String body) {
        return oauth(() -> {
            Oid4vci.Answer a = vci.deferred(bearer(auth), json(body));
            return Response.status(a.status()).entity(a.body().toString()).header("Cache-Control", "no-store").build();
        });
    }

    @POST
    @Path("oid4vci/notification")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response notification(@HeaderParam("Authorization") String auth, String body) {
        return oauth(() -> {
            vci.notification(bearer(auth), json(body));
            return Response.noContent().build();
        });
    }

    // ---------------------------------------------------------------------------------------------- internal API

    @POST
    @Path("v1/issuer/offers")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createOffer(@HeaderParam("Idempotency-Key") String key, String body) {
        return idem.run(key, "vci-offer", body, () -> MandateResource.handle(() -> {
            JsonNode b = MandateResource.body(body);
            Oid4vci.Offer o = vci.createOffer(MandateResource.text(b, "credential_configuration_id"), b.path("claims"),
                    b.path("tx_code").asBoolean(true), b.path("deferred").asBoolean(false), b.path("digilocker_push").asBoolean(false));
            return Response.status(201).entity(o).build();
        }));
    }

    @POST
    @Path("v1/issuer/offers/{id}/ready")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response ready(@PathParam("id") String id, @HeaderParam("Idempotency-Key") String key, String body) {
        if (!id.matches(ID)) return Problems.of(404, "no offer " + id);
        return idem.run(key, "vci-ready:" + id, body, () -> MandateResource.handle(() -> {
            JsonNode b = body == null || body.isBlank() ? Jwk.JSON.createObjectNode() : MandateResource.body(body);
            vci.ready(id, b.has("claims") ? b.path("claims") : null);
            return Response.noContent().build();
        }));
    }

    @POST
    @Path("v1/issuer/credentials/{id}/status")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response status(@PathParam("id") String id, @HeaderParam("Idempotency-Key") String key, String body) {
        if (!id.matches(ID)) return Problems.of(404, "no credential " + id);
        return idem.run(key, "vci-status:" + id, body, () -> MandateResource.handle(() -> {
            String s = MandateResource.text(MandateResource.body(body), "status");
            int v = switch (s) {
                case "valid" -> StatusList.VALID;
                case "revoked" -> StatusList.INVALID;
                case "suspended" -> StatusList.SUSPENDED;
                default -> throw new Mandates.Problem(400, "status: valid, suspended or revoked");
            };
            vci.setStatus(id, v);
            return Response.ok(Jwk.JSON.createObjectNode().put("credential_id", id).put("status", s).toString()).build();
        }));
    }

    // --------------------------------------------------------------------------------------------------- helpers

    static String bearer(String auth) {
        return auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7) ? auth.substring(7).trim() : null;
    }

    static JsonNode json(String body) {
        try {
            return body == null || body.isBlank() ? null : Jwk.JSON.readTree(body);
        } catch (java.io.IOException e) {
            throw new Oid4vci.Error(400, "invalid_credential_request", "unreadable JSON");
        }
    }

    static Response oauth(Supplier<Response> s) {
        try {
            return s.get();
        } catch (Oid4vci.Error e) {
            Response.ResponseBuilder b = Response.status(e.status).type(MediaType.APPLICATION_JSON).entity(e.body().toString()).header("Cache-Control", "no-store");
            if (e.status == 401) b.header("WWW-Authenticate", "Bearer error=\"invalid_token\"");
            return b.build();
        } catch (Mandates.Problem p) {
            return Problems.of(p.status, p.getMessage());
        }
    }
}
