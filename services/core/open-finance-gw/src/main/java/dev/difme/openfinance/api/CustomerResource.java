package dev.difme.openfinance.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.openfinance.core.Actions;
import dev.difme.openfinance.core.Grants;
import dev.difme.openfinance.core.Store;
import dev.difme.openfinance.fapi.OAuthError;
import dev.difme.openfinance.ports.Ports;
import dev.difme.vc.jose.Jwk;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

/**
 * The customer's side, for the bank app. The edge verifies the sign-in and names the customer in two headers, which it
 * removes from what clients send; the mesh admits only the edge here.
 */
@Path("/of/v1/customer")
@Consumes(MediaType.APPLICATION_JSON)
public class CustomerResource {
    @Inject Store store;
    @Inject Grants grants;
    @Inject Actions actions;
    @HeaderParam("X-Difme-Investor") String investor;
    @HeaderParam("X-Difme-Account") String account;

    private String customer() {
        if (investor == null || !investor.matches("[A-Za-z0-9._-]{1,64}")) throw new Ports.Refused(401, "sign in first");
        return investor;
    }

    private static ObjectNode hold(String action, JsonNode statement, String digest) {
        ObjectNode o = Jwk.JSON.createObjectNode().put("action", action).put("digest", digest);
        o.set("statement", statement);
        return o;
    }

    @POST
    @Path("/approvals")
    public Response open(byte[] body) {
        return Web.response(Web.run(() -> {
            JsonNode b = Web.body(body);
            String c = customer();
            if (account == null || !account.matches("[A-Za-z0-9._-]{1,64}")) throw new Ports.Refused(403, "no bank account is linked to this sign-in");
            Grants.Approval a = grants.open(b.path("client_id").asText(""), b.path("request_uri").asText(null), c, account);
            return Web.json(200, hold("grant", a.statement(), a.digest()));
        })).build();
    }

    private record Decision(boolean approve, JsonNode jwk, String event, String eat) {}

    private static Decision decision(byte[] body) {
        JsonNode b = Web.body(body), ev = b.path("surface_event");
        if (!b.path("approve").isBoolean()) throw OAuthError.request("approve: true or false");
        return new Decision(b.path("approve").asBoolean(), b.path("holder_jwk"), ev.path("event_jws").asText(null), ev.path("device_eat").asText(null));
    }

    @POST
    @Path("/approvals/{id}/decision")
    public Response decide(@PathParam("id") String id, byte[] body) {
        return Web.response(Web.run(() -> {
            Decision d = decision(body);
            Grants.Answer a = grants.decide(id, customer(), d.approve(), d.jwk(), d.event(), d.eat());
            ObjectNode o = Jwk.JSON.createObjectNode().put("redirect", a.redirect());
            if (a.grantId() != null) o.put("grant_id", a.grantId());
            return Web.json(200, o);
        })).build();
    }

    @GET
    @Path("/permissions")
    public Response permissions() { return Web.response(Web.run(() -> Web.json(200, actions.permissions(customer())))).build(); }

    /** Ending a permission needs no more than the sign-in: it can only take power away. */
    @POST
    @Path("/grants/{id}/revoke")
    public Response revoke(@PathParam("id") String id) {
        return Web.response(Web.run(() -> {
            Store.Grant g = store.grant(id);
            if (g == null || !g.customer().equals(customer())) throw new Ports.Refused(404, "no such permission");
            grants.revoke(id, "customer");
            return Web.json(200, Jwk.JSON.createObjectNode().put("grant_id", id).put("state", "REVOKED"));
        })).build();
    }

    @GET
    @Path("/holds")
    public Response holds() {
        return Web.response(Web.run(() -> {
            ObjectNode o = Jwk.JSON.createObjectNode();
            ArrayNode l = o.putArray("holds");
            for (Actions.Hold h : actions.holds(customer())) l.add(hold(h.action(), h.statement(), h.digest()));
            return Web.json(200, o);
        })).build();
    }

    @POST
    @Path("/holds/{id}/decision")
    public Response answer(@PathParam("id") String id, byte[] body) {
        return Web.response(Web.run(() -> {
            Decision d = decision(body);
            return Web.json(200, actions.decide(customer(), id, d.approve(), d.jwk(), d.event(), d.eat()));
        })).build();
    }

    @GET
    @Path("/audit")
    public Response audit() {
        return Web.response(Web.run(() -> {
            ObjectNode o = Jwk.JSON.createObjectNode();
            ArrayNode l = o.putArray("entries");
            for (Store.Audit a : store.audits(customer(), 200))
                l.addObject().put("grant_id", a.grantId()).put("actor", a.actor()).put("action", a.action()).put("subject", a.subject())
                        .put("outcome", a.outcome()).put("at", a.at());
            return Web.json(200, o);
        })).build();
    }
}
