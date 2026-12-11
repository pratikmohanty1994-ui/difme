package dev.difme.vc.api;

import com.fasterxml.jackson.databind.JsonNode;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.surface.EatAppraiser;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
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
    @Inject EatAppraiser eat;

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
}
