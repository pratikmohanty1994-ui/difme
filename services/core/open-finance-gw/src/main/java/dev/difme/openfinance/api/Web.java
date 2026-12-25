package dev.difme.openfinance.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.exchange.rails.A2AMandateRail;
import dev.difme.openfinance.fapi.OAuthError;
import dev.difme.openfinance.ports.Ports;
import dev.difme.vc.jose.Form;
import dev.difme.vc.jose.Jwk;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.jboss.logging.Logger;

/** Requests in, answers out: one place that turns what the core throws into HTTP. */
final class Web {
    private Web() {}

    static final String JSON = "application/json", PROBLEM = "application/problem+json";

    /** What the two endpoints that take a form read from it. */
    private static final Set<String> PARAMETERS = Set.of("client_assertion_type", "client_assertion", "client_id", "request_uri", "redirect_uri",
            "code_challenge", "code_challenge_method", "response_type", "state", "authorization_details", "grant_management_action", "grant_id",
            "grant_type", "code", "code_verifier", "refresh_token", "resource");

    record Answer(int status, String type, byte[] body, String challenge) {}

    static Answer json(int status, JsonNode body) { return new Answer(status, JSON, bytes(body), null); }

    private static byte[] bytes(JsonNode n) { return n.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8); }

    private static Answer problem(int status, String title) {
        return new Answer(status, PROBLEM, bytes(Jwk.JSON.createObjectNode().put("type", "about:blank").put("title", title).put("status", status)), null);
    }

    static Answer run(Supplier<Answer> s) {
        try {
            return s.get();
        } catch (OAuthError e) {
            ObjectNode b = Jwk.JSON.createObjectNode().put("error", e.code).put("error_description", e.getMessage());
            // the code alone goes into the header: a description may hold characters a header may not
            String ch = e.status == 401 && !e.code.equals("invalid_client") || e.status == 403 ? "DPoP error=\"" + e.code + "\", algs=\"ES256 PS256\"" : null;
            return new Answer(e.status, JSON, bytes(b), ch);
        } catch (Ports.Refused e) {
            return problem(e.status, e.getMessage());
        } catch (A2AMandateRail.NotFound e) {
            return problem(404, "the rail does not know it");
        } catch (A2AMandateRail.Conflict e) {
            return problem(409, e.getMessage());
        } catch (A2AMandateRail.Invalid e) {
            return problem(422, e.getMessage());
        } catch (dev.difme.vc.store.Db.BadText e) {
            return problem(400, e.getMessage());
        } catch (Ports.Unavailable | A2AMandateRail.Unavailable | IllegalStateException e) {
            Logger.getLogger(Web.class).warnf(e, "unavailable");
            return problem(503, "temporarily unavailable; repeat the request with the same Idempotency-Key");
        }
    }

    static Response.ResponseBuilder response(Answer a) {
        Response.ResponseBuilder r = Response.status(a.status()).type(a.type()).header("Cache-Control", "no-store").entity(a.body());
        if (a.challenge() != null) r.header("WWW-Authenticate", a.challenge());
        return r;
    }

    /** A header's only value; null when it is missing or repeated (a repeated one is ambiguous, so it counts for nothing). */
    static String header(HttpHeaders h, String name) {
        List<String> v = h.getRequestHeader(name);
        return v == null || v.size() != 1 ? null : v.get(0);
    }

    /** RFC 6749 §3.1: a parameter sent twice makes the request invalid; an empty one counts as absent. */
    static Map<String, String> form(String body) {
        try {
            return Form.parse(body, PARAMETERS, 64 * 1024);
        } catch (IllegalArgumentException e) {
            throw OAuthError.request(e.getMessage());
        }
    }

    static String param(Map<String, String> form, String name) {
        if (!PARAMETERS.contains(name)) throw new IllegalArgumentException(name);
        String v = form.get(name);
        return v == null || v.isEmpty() ? null : v;
    }

    static JsonNode body(byte[] b) {
        try {
            JsonNode n = b == null || b.length == 0 ? null : Jwk.JSON.readTree(b);
            if (n == null || !n.isObject()) throw OAuthError.request("a JSON object is required");
            return n;
        } catch (java.io.IOException e) {
            throw OAuthError.request("unreadable JSON");
        }
    }
}
