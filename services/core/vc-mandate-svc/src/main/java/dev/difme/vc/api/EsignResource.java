package dev.difme.vc.api;

import com.fasterxml.jackson.databind.JsonNode;
import dev.difme.vc.esign.Esign;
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

/** eSign apart from the mandates' own: the ESP's answer, and documents of other platform services (ADR-035). */
@Path("/v1/esign")
public class EsignResource {
    private static final String ID = "[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}";
    static final int MAX_DOCUMENT = 20_000;
    @Inject Esign esign;
    @Inject Idempotency idem;

    /** The ASP's responseUrl (CCA eSign API 3.3 §3.5): the ESP posts {@code <EsignResp>} here; it must verify under the ESP's pinned key. */
    @POST
    @Path("/response")
    @Consumes({MediaType.APPLICATION_XML, MediaType.TEXT_XML})
    @Produces(MediaType.APPLICATION_JSON)
    public Response response(String xml) {
        return MandateResource.handle(() -> Response.ok(esign.onResponse(xml)).build());
    }

    /**
     * Signs a document of another platform service: the account-opening terms of the bank. The body carries the text the
     * customer read, the customer's trusted-surface event over its digest, and the device EAT. The mesh admits the
     * saga-orchestrator alone.
     */
    @POST
    @Path("/documents")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response start(@HeaderParam("Idempotency-Key") String key, @HeaderParam("X-Forwarded-Client-Cert") String xfcc, String body) {
        return idem.run(key, "esign-document", body, () -> MandateResource.handle(() -> {
            JsonNode b = MandateResource.body(body), ev = b.path("surface_event"), jwk = b.path("holder_jwk");
            String reference = MandateResource.text(b, "reference"), document = MandateResource.text(b, "document");
            if (!reference.matches(ID)) return Problems.of(400, "reference: a UUIDv7");
            if (document.isBlank() || document.length() > MAX_DOCUMENT) return Problems.of(400, "document: the text, up to " + MAX_DOCUMENT + " characters");
            if (!jwk.isObject()) return Problems.of(400, "holder_jwk is required");
            return Response.status(202).entity(esign.startDocument(reference, document, jwk, MandateResource.optText(ev, "event_jws"),
                    MandateResource.optText(ev, "device_eat"), MandateResource.callers(xfcc))).build();
        }));
    }

    @GET
    @Path("/documents/{reference}/{txn}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response get(@PathParam("reference") String reference, @PathParam("txn") String txn) {
        if (!reference.matches(ID) || !txn.matches(ID)) return Problems.of(404, "no eSign transaction " + txn);
        return MandateResource.handle(() -> Response.ok(esign.get(reference, txn)).build());
    }

    /** The text the ESP shows the signer (docUrl); its SHA-256 is the InputHash. */
    @GET
    @Path("/documents/{txn}")
    @Produces(MediaType.TEXT_PLAIN + ";charset=UTF-8")
    public Response document(@PathParam("txn") String txn) {
        if (!txn.matches(ID)) return Problems.of(404, "no signed document " + txn);
        return MandateResource.handle(() -> Response.ok(esign.documentOf(txn)).build());
    }
}
