package dev.difme.vc.api;

import com.fasterxml.jackson.databind.JsonNode;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.mandate.Mandates;
import dev.difme.vc.store.Db;
import dev.difme.vc.surface.EatAppraiser;
import dev.difme.vc.surface.SurfaceEvents;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

/**
 * The trusted surface's challenge relay (ADR-034 §5): the device asks for the attestation verifier's nonce, puts it in
 * the EAT it attaches to a surface event, and the verifier checks it was issued to that device, is fresh and is used
 * once. A nonce is useless without the device key, so the relay needs no more than the device id.
 */
@Path("/v1/surface")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class SurfaceResource {
    static final String DEVICE = "^[A-Za-z0-9._:-]{1,128}$";
    private static final String ID = "[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}";
    @Inject EatAppraiser eat;
    @Inject SurfaceEvents surface;
    @Inject Db db;
    @Inject Idempotency idem;

    @POST
    @Path("/challenges")
    public Response challenge(String body) {
        return MandateResource.handle(() -> {
            JsonNode b = MandateResource.body(body);
            String device = MandateResource.text(b, "device_id");
            if (device == null || !device.matches(DEVICE)) return Problems.of(400, "device_id: 1 to 128 of A-Z a-z 0-9 . _ : -");
            return eat.challenge(device)
                    .map(c -> Response.ok(Jwk.JSON.createObjectNode().put("device_id", device).put("nonce", B64.enc(c.nonce()))
                            .put("expires_at_ms", c.expiresAtMs())).build())
                    .orElseGet(() -> Problems.of(503, "attestation verifier unavailable"));
        });
    }

    /**
     * Checks and spends one trusted-surface event for another platform service (ADR-040): the open-finance gateway's
     * grants, held payments and service requests, and the processing consents of the confidential runtime. The caller
     * says what must have been confirmed (action, subject, digest) and whose key must have signed; it learns only that
     * it was, never a reusable proof. The mesh admits those two services alone.
     */
    @POST
    @Path("/confirmations")
    public Response confirm(@HeaderParam("Idempotency-Key") String key, String body) {
        return idem.run(key, "surface-confirm", body, () -> MandateResource.handle(() -> {
            JsonNode b = MandateResource.body(body), ev = b.path("surface_event"), jwk = b.path("holder_jwk");
            String action = MandateResource.text(b, "action"), subject = MandateResource.text(b, "subject_id"), digest = MandateResource.text(b, "digest");
            if (!SurfaceEvents.CONFIRMABLE.contains(action)) return Problems.of(400, "action: grant, instruct, service or consent");
            if (!subject.matches(ID)) return Problems.of(400, "subject_id: a UUIDv7");
            if (!digest.matches("[A-Za-z0-9_-]{43}")) return Problems.of(400, "digest: base64url SHA-256");
            if (!jwk.isObject()) return Problems.of(400, "holder_jwk is required");
            long now = System.currentTimeMillis() / 1000;
            SurfaceEvents.Event e;
            try {
                e = surface.verify(MandateResource.text(ev, "event_jws"), MandateResource.text(ev, "device_eat"), jwk, action, subject, digest, now);
            } catch (SurfaceEvents.Refused r) {
                return Problems.of(403, r.getMessage());
            }
            db.tx(c -> { Mandates.consume(c, e, now); return null; });
            return Response.ok(Jwk.JSON.createObjectNode().put("action", action).put("subject_id", subject).put("jti", e.jti())
                    .put("holder_jkt", Jwk.thumbprint(jwk)).put("device_id", e.deviceId()).put("confirmed_at", now).toString()).build();
        }));
    }
}
