package dev.difme.openfinance.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.openfinance.core.Grants;
import dev.difme.openfinance.core.Store;
import dev.difme.openfinance.fapi.ClientAssertion;
import dev.difme.openfinance.fapi.Dpop;
import dev.difme.openfinance.fapi.OAuthError;
import dev.difme.vc.jose.Jwk;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/** The authorization server's endpoints: metadata, pushed requests, the way to the customer, tokens; and client registration for operators. */
@Path("/")
public class OAuthResource {
    @Inject Store store;
    @Inject Grants grants;
    @Inject Wiring.GatewayKey key;
    @ConfigProperty(name = "difme.of.approval-url") String approvalUrl;

    @GET
    @Path("/.well-known/oauth-authorization-server")
    public Response metadata() {
        String iss = grants.config().issuer();
        ObjectNode m = Jwk.JSON.createObjectNode().put("issuer", iss).put("authorization_endpoint", iss + "/of/oauth/authorize")
                .put("token_endpoint", iss + "/of/oauth/token").put("pushed_authorization_request_endpoint", iss + "/of/oauth/par")
                .put("jwks_uri", iss + "/.well-known/jwks.json").put("require_pushed_authorization_requests", true)
                .put("authorization_response_iss_parameter_supported", true).put("grant_management_action_required", false);
        list(m, "response_types_supported", "code");
        list(m, "grant_types_supported", "authorization_code", "refresh_token");
        list(m, "code_challenge_methods_supported", "S256");
        list(m, "token_endpoint_auth_methods_supported", "private_key_jwt");
        list(m, "token_endpoint_auth_signing_alg_values_supported", "ES256", "PS256");
        list(m, "dpop_signing_alg_values_supported", "ES256", "PS256");
        list(m, "authorization_details_types_supported", "account_read", "payment_initiation", "service_initiation");
        list(m, "grant_management_actions_supported", "create", "merge", "replace", "query", "revoke");
        return Web.response(Web.json(200, m)).build();
    }

    @GET
    @Path("/.well-known/oauth-protected-resource")
    public Response resource() {
        String iss = grants.config().issuer();
        ObjectNode m = Jwk.JSON.createObjectNode().put("resource", iss).put("jwks_uri", iss + "/.well-known/jwks.json").put("dpop_bound_access_tokens_required", true);
        list(m, "authorization_servers", iss);
        return Web.response(Web.json(200, m)).build();
    }

    private static void list(ObjectNode m, String name, String... values) {
        ArrayNode a = m.putArray(name);
        for (String v : values) a.add(v);
    }

    /** The public key of the signatures on the gateway's answers. */
    @GET
    @Path("/.well-known/jwks.json")
    public Response jwks() {
        return Web.response(Web.run(() -> {
            ObjectNode m = Jwk.JSON.createObjectNode();
            m.putArray("keys").add(key.jwk().put("kid", key.signer().kid()).put("use", "sig").put("alg", "ES256"));
            return Web.json(200, m);
        })).build();
    }

    private String client(Map<String, String> f) {
        String id = ClientAssertion.verify(Web.param(f, "client_assertion_type"), Web.param(f, "client_assertion"), grants.config().issuer(), Wiring.now(), c -> {
            Store.Client k = store.client(c);
            return k == null || k.assistant() ? null : k.jwk();
        }, store::first);
        String named = Web.param(f, "client_id");
        if (named != null && !named.equals(id)) throw OAuthError.client("client_id is not the authenticated client");
        return id;
    }

    private String proof(HttpHeaders h, String path) {
        return Dpop.verify(Web.header(h, "DPoP"), "POST", grants.config().issuer() + path, null, Wiring.now(), store::first);
    }

    @POST
    @Path("/of/oauth/par")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public Response push(@Context HttpHeaders h, String body) {
        return Web.response(Web.run(() -> {
            Map<String, String> f = Web.form(body);
            String client = client(f), jkt = proof(h, "/of/oauth/par");
            if (Web.param(f, "request_uri") != null) throw OAuthError.request("request_uri is not accepted here");
            Grants.Pushed p = grants.push(client, Web.param(f, "redirect_uri"), Web.param(f, "code_challenge"), Web.param(f, "code_challenge_method"),
                    Web.param(f, "response_type"), Web.param(f, "state"), Web.param(f, "authorization_details"), Web.param(f, "grant_management_action"),
                    Web.param(f, "grant_id"), jkt);
            return Web.json(201, Jwk.JSON.createObjectNode().put("request_uri", p.requestUri()).put("expires_in", p.expiresIn()));
        })).build();
    }

    /** Sends the customer's browser to their bank app, which signs them in and shows the request. Nothing is decided here. */
    @GET
    @Path("/of/oauth/authorize")
    public Response authorize(@QueryParam("client_id") String client, @QueryParam("request_uri") String uri) {
        if (client == null || uri == null || client.length() > 64 || uri.length() > 200)
            return Web.response(Web.run(() -> { throw OAuthError.request("client_id and a pushed request_uri are required"); })).build();
        return toBank(approvalUrl, client, uri);
    }

    static Response toBank(String approvalUrl, String client, String uri) {
        return away(approvalUrl + "?client_id=" + URLEncoder.encode(client, StandardCharsets.UTF_8) + "&request_uri=" + URLEncoder.encode(uri, StandardCharsets.UTF_8));
    }

    static Response away(String url) {
        return Response.status(303).header("Cache-Control", "no-store").header("Referrer-Policy", "no-referrer").header("Location", url).build();
    }

    @POST
    @Path("/of/oauth/token")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public Response token(@Context HttpHeaders h, String body) {
        return Web.response(Web.run(() -> {
            Map<String, String> f = Web.form(body);
            String client = client(f), jkt = proof(h, "/of/oauth/token"), type = Web.param(f, "grant_type");
            Grants.Tokens t = switch (type == null ? "" : type) {
                case "authorization_code" -> grants.redeem(client, Web.param(f, "code"), Web.param(f, "redirect_uri"), Web.param(f, "code_verifier"), jkt);
                case "refresh_token" -> grants.refresh(client, Web.param(f, "refresh_token"), jkt);
                default -> throw new OAuthError(400, "unsupported_grant_type", "authorization_code or refresh_token");
            };
            ObjectNode b = Jwk.JSON.createObjectNode().put("access_token", t.accessToken()).put("token_type", "DPoP").put("expires_in", t.expiresIn())
                    .put("refresh_token", t.refreshToken()).put("grant_id", t.grantId());
            b.set("authorization_details", t.details());
            return Web.json(200, b);
        })).build();
    }

    /** Registers an agent: for operators, inside the cluster only (no route leads here from outside). */
    @PUT
    @Path("/internal/clients/{id}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response register(@PathParam("id") String id, byte[] body) {
        return Web.response(Web.run(() -> {
            JsonNode b = Web.body(body), jwk = b.path("jwk"), redirects = b.path("redirect_uris");
            String name = b.path("name").asText("");
            checkNames(id, name, redirects, false);
            try {
                Jwk.toKey(jwk);
            } catch (IllegalArgumentException e) {
                throw OAuthError.request("jwk: " + e.getMessage());
            }
            if (jwk.has("d")) throw OAuthError.request("jwk: a public key only");
            if (!store.register(new Store.Client(id, name, jwk, redirects, null), Wiring.now())) throw new OAuthError(409, "invalid_client_metadata", "the id belongs to another key");
            return Web.json(200, Jwk.JSON.createObjectNode().put("client_id", id).put("keyid", Jwk.thumbprint(jwk)));
        })).build();
    }

    static void checkNames(String id, String name, JsonNode redirects, boolean loopback) {
        if (!id.matches("[a-z0-9][a-z0-9-]{2,63}")) throw OAuthError.request("client id: 3 to 64 of a-z 0-9 -");
        if (name.isBlank() || name.length() > 80 || name.chars().anyMatch(Character::isISOControl)) throw OAuthError.request("name: 1 to 80 characters");
        if (!redirects.isArray() || redirects.isEmpty() || redirects.size() > 5) throw OAuthError.request("redirect_uris: 1 to 5");
        for (JsonNode r : redirects)
            if (!r.asText().matches("https://[a-z0-9.-]+(:[0-9]{1,5})?/[A-Za-z0-9._~/-]{0,200}") && !(loopback && r.asText().matches(Store.Client.LOOPBACK)))
                throw OAuthError.request("redirect_uris: https" + (loopback ? ", or http on 127.0.0.1, [::1] or localhost without a port" : "") + ", without query or fragment");
    }
}
