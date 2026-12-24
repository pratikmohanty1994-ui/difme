package dev.difme.openfinance.api;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.openfinance.core.Actions;
import dev.difme.openfinance.core.Grants;
import dev.difme.openfinance.core.Store;
import dev.difme.openfinance.fapi.Dpop;
import dev.difme.openfinance.fapi.HttpSignatures;
import dev.difme.openfinance.fapi.OAuthError;
import dev.difme.openfinance.ports.Ports;
import dev.difme.vc.jose.Jwk;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import java.util.function.Function;

/** What agents call with a DPoP-bound token. Requests that change something are signed by the agent, every answer by the gateway. */
@Path("/of/v1")
public class AgentResource {
    @Inject Store store;
    @Inject Grants grants;
    @Inject Actions actions;
    @Inject Wiring.GatewayKey key;

    record Caller(Store.Grant grant, String jkt) {}

    /** The address clients use, whatever Host the request carried on its way here. */
    private String uri(UriInfo u) {
        String q = u.getRequestUri().getRawQuery();
        return grants.config().issuer() + u.getRequestUri().getRawPath() + (q == null ? "" : "?" + q);
    }

    private Response answer(String method, UriInfo u, HttpHeaders h, byte[] signedBody, Function<Caller, Web.Answer> work) {
        String uri = uri(u);
        Web.Answer a = Web.run(() -> {
            String auth = Web.header(h, "Authorization");
            if (auth == null || !auth.regionMatches(true, 0, "DPoP ", 0, 5)) throw OAuthError.token("a DPoP-bound access token is required");
            String token = auth.substring(5).trim();
            String jkt = Dpop.verify(Web.header(h, "DPoP"), method, uri, token, Wiring.now(), store::first);
            Store.Grant g = grants.authenticate(token, jkt);
            if (signedBody != null)
                HttpSignatures.verifyRequest(method, uri, n -> Web.header(h, n), signedBody, store.client(g.clientId()).jwk(), Wiring.now());
            return work.apply(new Caller(g, jkt));
        });
        try {
            HttpSignatures.Signed s = HttpSignatures.signResponse(a.status(), method, uri, a.body(), key.signer(), Wiring.now());
            return Web.response(a).header("Content-Digest", s.contentDigest()).header("Signature-Input", s.input()).header("Signature", s.signature()).build();
        } catch (RuntimeException e) {
            // an unsigned answer would be no evidence; what was asked is idempotent, so the agent repeats it
            org.jboss.logging.Logger.getLogger(AgentResource.class).warnf("answer not signed: %s", e.getMessage());
            return Web.response(Web.run(() -> { throw new Ports.Unavailable("security module", e); })).build();
        }
    }

    @GET
    @Path("/accounts/balances")
    public Response balances(@Context UriInfo u, @Context HttpHeaders h) {
        return answer("GET", u, h, null, c -> Web.json(200, actions.balances(c.grant())));
    }

    @GET
    @Path("/accounts/{ref}/transactions")
    public Response transactions(@Context UriInfo u, @Context HttpHeaders h, @PathParam("ref") String ref) {
        return answer("GET", u, h, null, c -> Web.json(200, actions.transactions(c.grant(), ref)));
    }

    @GET
    @Path("/mandates")
    public Response mandates(@Context UriInfo u, @Context HttpHeaders h) {
        return answer("GET", u, h, null, c -> Web.json(200, actions.mandates(c.grant())));
    }

    @POST
    @Path("/payments")
    public Response pay(@Context UriInfo u, @Context HttpHeaders h, byte[] body) {
        return answer("POST", u, h, body == null ? new byte[0] : body, c -> {
            Actions.Done d = actions.pay(c.grant(), Web.header(h, "Idempotency-Key"), c.jkt(), Web.body(body));
            return Web.json(d.status(), d.body());
        });
    }

    @GET
    @Path("/payments/{id}")
    public Response payment(@Context UriInfo u, @Context HttpHeaders h, @PathParam("id") String id) {
        return answer("GET", u, h, null, c -> Web.json(200, actions.paymentState(c.grant(), id)));
    }

    @POST
    @Path("/services/{verb}")
    public Response service(@Context UriInfo u, @Context HttpHeaders h, @PathParam("verb") String verb, byte[] body) {
        return answer("POST", u, h, body == null ? new byte[0] : body, c -> {
            Actions.Done d = actions.service(c.grant(), Web.header(h, "Idempotency-Key"), verb, Web.body(body));
            return Web.json(d.status(), d.body());
        });
    }

    @GET
    @Path("/service-requests/{id}")
    public Response serviceRequest(@Context UriInfo u, @Context HttpHeaders h, @PathParam("id") String id) {
        return answer("GET", u, h, null, c -> Web.json(200, actions.serviceState(c.grant(), id)));
    }

    /** Grant management: an agent sees and ends the grant its token belongs to, and no other. */
    @GET
    @Path("/grants/{id}")
    public Response grant(@Context UriInfo u, @Context HttpHeaders h, @PathParam("id") String id) {
        return answer("GET", u, h, null, c -> {
            Store.Grant g = own(c, id);
            ObjectNode o = Jwk.JSON.createObjectNode().put("grant_id", g.id()).put("level", g.level()).put("state", g.state()).put("expires_at", g.exp());
            o.set("authorization_details", g.details());
            return Web.json(200, o);
        });
    }

    @DELETE
    @Path("/grants/{id}")
    public Response end(@Context UriInfo u, @Context HttpHeaders h, @PathParam("id") String id) {
        return answer("DELETE", u, h, null, c -> {
            grants.revoke(own(c, id).id(), "agent");
            return Web.json(200, Jwk.JSON.createObjectNode().put("grant_id", id).put("state", "REVOKED"));
        });
    }

    private static Store.Grant own(Caller c, String id) {
        if (!c.grant().id().equals(id)) throw new Ports.Refused(404, "no such grant");
        return c.grant();
    }
}
