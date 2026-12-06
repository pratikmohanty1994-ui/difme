package dev.difme.vc.api;

import dev.difme.vc.esign.Esign;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

/** The ASP's responseUrl (CCA eSign API 3.3 §3.5): the ESP posts {@code <EsignResp>} here; it must verify under the ESP's pinned key. */
@Path("/v1/esign/response")
public class EsignResource {
    @Inject Esign esign;

    @POST
    @Consumes({MediaType.APPLICATION_XML, MediaType.TEXT_XML})
    @Produces(MediaType.APPLICATION_JSON)
    public Response response(String xml) {
        return MandateResource.handle(() -> Response.ok(esign.onResponse(xml)).build());
    }
}
