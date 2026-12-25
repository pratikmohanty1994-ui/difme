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
    @Inject dev.difme.vc.esign.Esign esign;

    /** The SPIFFE ids the mesh reports for this request (X-Forwarded-Client-Cert URI=...); a forged header can only refuse. */
    static List<String> callers(String xfcc) {
        List<String> out = new ArrayList<>();
        if (xfcc == null) return out;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?:^|[;,])\\s*URI=\"?(spiffe://[^;,\"]+)").matcher(xfcc);
        while (m.find()) out.add(m.group(1));
        return out;
    }

    @POST
    @Path("/open")
    public Response register(@HeaderParam("Idempotency-Key") String key, String body) {
        return idem.run(key, "open", body, () -> handle(() -> {
            JsonNode b = body(body);
            JsonNode ev = b.path("surface_event");
            return Response.status(201).entity(mandates.register(text(b, "jws"), text(ev, "event_jws"), text(ev, "device_eat"))).build();
        }));
    }

    /** The caller's own mandates, by a proof their holder key signs now (ADR-039): also those given to outside agents. */
    @POST
    @Path("/held")
    public Response held(String body) {
        return handle(() -> Response.ok(mandates.held(text(body(body), "proof"))).header("Cache-Control", "no-store").build());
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
            JsonNode ev = b.path("surface_event");
            Mandates.Check c = mandates.check(id, text(b, "jws"), chain, ev.isObject() ? text(ev, "event_jws") : null,
                    ev.isObject() ? text(ev, "device_eat") : null);
            return Response.status(c.allowed() ? 200 : 422).entity(c).build();
        }));
    }

    /** The payment after an allowed closed mandate failed: give the reservation back (ADR-035). Rails and mf only. */
    @POST
    @Path("/{id}/release")
    public Response release(@PathParam("id") String id, @HeaderParam("Idempotency-Key") String key, String body) {
        if (!id.matches(ID)) return Problems.of(404, "no mandate " + id);
        return idem.run(key, "release:" + id, body, () -> handle(() -> {
            JsonNode b = body(body);
            String closed = text(b, "closed_mandate_id"), reason = b.path("reason").asText("payment_failed");
            if (!closed.matches(ID)) throw new Mandates.Problem(400, "closed_mandate_id: a UUIDv7");
            if (!java.util.Set.of("payment_failed", "payment_reversed", "order_cancelled").contains(reason))
                throw new Mandates.Problem(400, "reason: payment_failed, payment_reversed or order_cancelled");
            return Response.ok(mandates.release(id, closed, reason)).build();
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

    @POST
    @Path("/{id}/pause")
    public Response pause(@PathParam("id") String id, @HeaderParam("Idempotency-Key") String key, String body) {
        return pause(id, true, key, body);
    }

    @POST
    @Path("/{id}/resume")
    public Response resume(@PathParam("id") String id, @HeaderParam("Idempotency-Key") String key, String body) {
        return pause(id, false, key, body);
    }

    private Response pause(String id, boolean paused, String key, String body) {
        if (!id.matches(ID)) return Problems.of(404, "no mandate " + id);
        return idem.run(key, (paused ? "pause:" : "resume:") + id, body, () -> handle(() -> {
            JsonNode b = body(body);
            return Response.ok(mandates.pause(id, paused, text(b, "event_jws"), text(b, "device_eat"))).build();
        }));
    }

    @POST
    @Path("/{id}/esign")
    public Response startESign(@PathParam("id") String id, @HeaderParam("Idempotency-Key") String key,
                               @HeaderParam("X-Forwarded-Client-Cert") String xfcc, String body) {
        if (!id.matches(ID)) return Problems.of(404, "no mandate " + id);
        List<String> who = callers(xfcc);
        return idem.run(key, "esign:" + id, body, () -> handle(() -> {
            JsonNode b = body(body);
            return Response.status(202).entity(esign.start(id, optText(b, "event_jws"), optText(b, "device_eat"), who)).build();
        }));
    }

    @GET
    @Path("/{id}/esign/{txn}")
    public Response getESign(@PathParam("id") String id, @PathParam("txn") String txn) {
        if (!id.matches(ID) || !txn.matches(ID)) return Problems.of(404, "no eSign transaction " + txn);
        return handle(() -> Response.ok(esign.get(id, txn)).build());
    }

    /** The document the ESP shows the signer (docUrl): the open mandate's JCS form, whose SHA-256 is the InputHash. */
    @GET
    @Path("/{id}/document")
    public Response document(@PathParam("id") String id) {
        if (!id.matches(ID)) return Problems.of(404, "no mandate " + id);
        return handle(() -> Response.ok(esign.document(id), MediaType.APPLICATION_JSON).build());
    }

    static String optText(JsonNode n, String f) {
        JsonNode v = n.path(f);
        return v.isTextual() ? v.asText() : null;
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
