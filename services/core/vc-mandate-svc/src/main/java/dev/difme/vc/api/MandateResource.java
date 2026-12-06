package dev.difme.vc.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.difme.vc.mandate.Mandates;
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
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/** Open mandates from the trusted surface, closed-mandate checks for the rails, and the kill switch (api/openapi/vc-mandate.openapi.yaml). */
@Path("/v1/mandates")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class MandateResource {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ID = "[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}";
    @Inject Mandates mandates;
    @Inject Idempotency idem;

    @POST
    @Path("/open")
    public Response register(@HeaderParam("Idempotency-Key") String key, String body) {
        return idem.run(key, "open", body, () -> handle(() -> {
            JsonNode b = body(body);
            JsonNode ev = b.path("surface_event");
            return Response.status(201).entity(mandates.register(text(b, "jws"), text(ev, "event_jws"), text(ev, "device_eat"))).build();
        }));
    }

    @GET
    @Path("/{id}")
    public Response get(@PathParam("id") String id) {
        if (!id.matches(ID)) return Problems.of(404, "no mandate " + id);
        return handle(() -> Response.ok(mandates.get(id)).build());
    }

    @POST
    @Path("/{id}/closed")
    public Response check(@PathParam("id") String id, @HeaderParam("Idempotency-Key") String key, String body) {
        if (!id.matches(ID)) return Problems.of(404, "no mandate " + id);
        return idem.run(key, "closed:" + id, body, () -> handle(() -> {
            JsonNode b = body(body);
            List<String> chain = null;
            if (b.has("delegation_chain")) {
                if (!b.path("delegation_chain").isArray()) throw new Mandates.Problem(400, "delegation_chain: an array");
                chain = new ArrayList<>();
                for (JsonNode l : b.path("delegation_chain")) chain.add(l.asText());
            }
            Mandates.Check c = mandates.check(id, text(b, "jws"), chain);
            return Response.status(c.allowed() ? 200 : 422).entity(c).build();
        }));
    }

    @POST
    @Path("/{id}/revoke")
    public Response revoke(@PathParam("id") String id, @HeaderParam("Idempotency-Key") String key, String body) {
        if (!id.matches(ID)) return Problems.of(404, "no mandate " + id);
        return idem.run(key, "revoke:" + id, body, () -> handle(() -> {
            JsonNode b = body(body);
            return Response.ok(mandates.revoke(id, text(b, "event_jws"), text(b, "device_eat"))).build();
        }));
    }

    static JsonNode body(String s) {
        try {
            JsonNode n = s == null || s.isBlank() ? null : JSON.readTree(s);
            if (n == null || !n.isObject()) throw new Mandates.Problem(400, "a JSON object is required");
            return n;
        } catch (java.io.IOException e) {
            throw new Mandates.Problem(400, "unreadable JSON");
        }
    }

    static String text(JsonNode n, String f) {
        JsonNode v = n.path(f);
        if (!v.isTextual()) throw new Mandates.Problem(400, f + " is required");
        return v.asText();
    }

    static Response handle(Supplier<Response> s) {
        try {
            return s.get();
        } catch (Mandates.Problem p) {
            return Problems.of(p.status, p.getMessage());
        } catch (ArithmeticException e) {
            return Problems.of(422, "amount out of range");
        }
    }
}
