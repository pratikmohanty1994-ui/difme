package dev.difme.openfinance.api;

import com.fasterxml.jackson.databind.JsonNode;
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
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Sign-in for shopping assistants that can neither sign requests nor keep a key (ADR-043): OAuth 2.1 for public clients as
 * MCP asks for it, with PKCE, a resource indicator and refresh tokens that work once. Its tokens open the commerce engine and
 * nothing here: the agents' API wants a DPoP key. Every payment waits for the customer in their bank app.
 */
@Path("/")
public class AssistantResource {
    @Inject Store store;
    @Inject Grants grants;
    @Inject Actions actions;
    @ConfigProperty(name = "difme.of.approval-url") String approvalUrl;
    @ConfigProperty(name = "difme.of.assistant-resource") String resource;

    @GET
    @Path("/.well-known/oauth-authorization-server/assistant")
    public Response metadata() {
        String base = grants.config().issuer();
        ObjectNode m = Jwk.JSON.createObjectNode().put("issuer", grants.issuer(Grants.ASSISTANT)).put("authorization_endpoint", base + "/of/oauth/assistant/authorize")
                .put("token_endpoint", base + "/of/oauth/assistant/token").put("authorization_response_iss_parameter_supported", true);
        m.putArray("response_types_supported").add("code");
        m.putArray("grant_types_supported").add("authorization_code").add("refresh_token");
        m.putArray("code_challenge_methods_supported").add("S256");
        m.putArray("token_endpoint_auth_methods_supported").add("none");
        return Web.response(Web.json(200, m)).build();
    }

    private Store.Client client(Map<String, String> f) {
        String id = Web.param(f, "client_id");
        Store.Client k = id == null || id.length() > 64 ? null : store.client(id);
        if (k == null || !k.assistant()) throw OAuthError.client("unknown client_id");
        return k;
    }

    private void forEngine(Map<String, String> f) {
        if (!resource.equals(Web.param(f, "resource"))) throw new OAuthError(400, "invalid_target", "resource must be " + resource);
    }

    /** Sends the customer to their bank app. An error goes back to the assistant only at an address it registered. */
    @GET
    @Path("/of/oauth/assistant/authorize")
    public Response authorize(@Context UriInfo u) {
        Response[] go = new Response[1];
        Web.Answer refused = Web.run(() -> {
            Map<String, String> f = Web.form(u.getRequestUri().getRawQuery());
            Store.Client k = client(f);
            String back = Web.param(f, "redirect_uri"), state = Web.param(f, "state");
            boolean known = false;
            for (JsonNode r : k.redirects()) known |= r.asText().equals(back);
            if (!known) throw OAuthError.request("redirect_uri is not registered for this client");
            try {
                forEngine(f);
                Grants.Pushed p = grants.pushAssistant(k.id(), back, Web.param(f, "code_challenge"), Web.param(f, "code_challenge_method"), Web.param(f, "response_type"), state);
                go[0] = OAuthResource.toBank(approvalUrl, k.id(), p.requestUri());
            } catch (OAuthError e) {
                go[0] = OAuthResource.away(back + "?error=" + enc(e.code) + "&error_description=" + enc(e.getMessage())
                        + (state == null || state.length() > 500 ? "" : "&state=" + enc(state)) + "&iss=" + enc(grants.issuer(Grants.ASSISTANT)));
            }
            return null;
        });
        return go[0] != null ? go[0] : Web.response(refused).build();
    }

    private static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }

    @POST
    @Path("/of/oauth/assistant/token")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public Response token(String body) {
        return Web.response(Web.run(() -> {
            Map<String, String> f = Web.form(body);
            String client = client(f).id(), type = Web.param(f, "grant_type");
            forEngine(f);
            Grants.Tokens t = switch (type == null ? "" : type) {
                case "authorization_code" -> grants.redeem(client, Web.param(f, "code"), Web.param(f, "redirect_uri"), Web.param(f, "code_verifier"), Grants.ASSISTANT);
                case "refresh_token" -> grants.refresh(client, Web.param(f, "refresh_token"), Grants.ASSISTANT);
                default -> throw new OAuthError(400, "unsupported_grant_type", "authorization_code or refresh_token");
            };
            return Web.json(200, Jwk.JSON.createObjectNode().put("access_token", t.accessToken()).put("token_type", "Bearer").put("expires_in", t.expiresIn()).put("refresh_token", t.refreshToken()));
        })).build();
    }

    // ---- for operators and the commerce engine, inside the cluster only (no route leads here from outside) ----

    /** Registers an assistant with the budget its customers are asked for. */
    @PUT
    @Path("/internal/assistants/{id}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response register(@PathParam("id") String id, byte[] body) {
        return Web.response(Web.run(() -> {
            JsonNode b = Web.body(body), limits = b.path("budget"), redirects = b.path("redirect_uris");
            String name = b.path("name").asText("");
            OAuthResource.checkNames(id, name, redirects);
            long per = limits.path("per_payment_minor").asLong(), month = limits.path("per_month_minor").asLong(), days = limits.path("days").asLong();
            String currency = limits.path("currency").asText("");
            if (per < 1 || month < per || month > 1_000_000_000_000L || days < 1 || days > 365 || !currency.matches("[A-Z]{3}"))
                throw OAuthError.request("budget: 0 < per_payment_minor <= per_month_minor, days 1 to 365, currency");
            ObjectNode kept = Jwk.JSON.createObjectNode().put("per_payment_minor", per).put("per_month_minor", month).put("days", days).put("currency", currency);
            if (!store.register(new Store.Client(id, name, Jwk.JSON.createObjectNode(), redirects, kept), Wiring.now()))
                throw new OAuthError(409, "invalid_client_metadata", "the id belongs to an agent with a key");
            return Web.json(200, Jwk.JSON.createObjectNode().put("client_id", id));
        })).build();
    }

    private Store.Grant grant(JsonNode b) { return grants.authenticate(b.path("token").asText(""), Grants.ASSISTANT); }

    /** Whose token this is. */
    @POST
    @Path("/internal/assistant/session")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response session(byte[] body) {
        return Web.response(Web.run(() -> Web.json(200, Jwk.JSON.createObjectNode().put("session", Grants.session(grant(Web.body(body))))))).build();
    }

    /** Asks for a basket's payment: 202, for the customer confirms it, or 422 beyond the budget. Repeating it is safe. */
    @POST
    @Path("/internal/assistant/payments")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response pay(byte[] body) {
        return Web.response(Web.run(() -> {
            JsonNode b = Web.body(body);
            Actions.Done d = actions.payBasket(grant(b), b.path("payee").asText(""), b.path("amount_minor").asLong(), b.path("currency").asText(""));
            return Web.json(d.status(), d.body());
        })).build();
    }

    @GET
    @Path("/internal/assistant/payments/{session}/{payee}")
    public Response payment(@PathParam("session") String session, @PathParam("payee") String payee) {
        return Web.response(Web.run(() -> Web.json(200, actions.basketPayment(session, payee)))).build();
    }
}
