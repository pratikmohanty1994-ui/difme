package dev.difme.vc.api;

import com.fasterxml.jackson.databind.JsonNode;
import dev.difme.vc.uidai.Sandbox;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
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
 * The UIDAI sandbox over HTTP (difme.uidai.sandbox.enabled; 404 otherwise). Every answer is simulated: the sandbox is
 * not UIDAI, and the paths besides the status URL's shape are DIFME's.
 */
@Path("/uidai-sandbox")
@Produces(MediaType.APPLICATION_JSON)
public class UidaiSandboxResource {
    @Inject Wiring.SandboxRef ref;
    @Inject Idempotency idem;

    @GET
    @Path("/.well-known/jwks.json")
    public Response jwks() { return run(() -> Response.ok(sandbox().jwks()).build()); }

    @POST
    @Path("/v1/credentials")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response issue(@HeaderParam("Idempotency-Key") String key, String body) {
        if (ref.sandbox() == null) return Problems.of(404, "the UIDAI sandbox is not enabled");
        return idem.run(key, "uidai-issue", body, () -> run(() -> {
            JsonNode b = MandateResource.body(body);
            return Response.status(201).entity(sandbox().issue(MandateResource.text(b, "resident"), MandateResource.text(b, "format"), b.path("holder_jwk"))).build();
        }));
    }

    @GET
    @Path("/credentials/status/{id}")
    @Produces("application/jwt")
    public Response status(@PathParam("id") String id) { return run(() -> Response.ok(sandbox().status(id), "application/jwt").build()); }

    @POST
    @Path("/v1/credentials/{id}/status")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response setStatus(@PathParam("id") String id, String body) {
        return run(() -> {
            sandbox().setStatus(id, MandateResource.text(MandateResource.body(body), "status"));
            return Response.noContent().build();
        });
    }

    private Sandbox sandbox() {
        if (ref.sandbox() == null) throw new Sandbox.Problem(404, "the UIDAI sandbox is not enabled");
        return ref.sandbox();
    }

    private static Response run(Supplier<Response> s) {
        try {
            return MandateResource.handle(s);
        } catch (Sandbox.Problem p) {
            return Problems.of(p.status, p.getMessage() + " (simulated)");
        } catch (IllegalStateException e) {
            return Problems.of(503, "security module unavailable");
        }
    }

}
