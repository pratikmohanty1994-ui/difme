package dev.difme.offermate.ports;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.offermate.jose.Jose;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

/**
 * The shopper's bank, through the open-finance gateway (ADR-040, FAPI 2.0): a pushed request with PKCE, the client named by
 * a signed assertion, tokens bound to the agent's key (DPoP), and each payment signed (RFC 9421). One key does it all, the
 * agent's in the security module. Requests go to {@code base} inside the mesh; what is signed names the public {@code issuer}.
 */
public final class OpenFinance implements Ports.Bank {
    private static final Duration FAST = Duration.ofSeconds(8);

    private final Clients.Service gateway;
    private final String issuer, clientId, returnUri;
    private final Ports.Keys keys;
    private final LongSupplier clock;
    private final SecureRandom random = new SecureRandom();

    public OpenFinance(String base, String issuer, String clientId, String returnUri, Ports.Keys keys, LongSupplier clock) {
        this.gateway = new Clients.Service(base, "open-finance gateway");
        this.issuer = issuer;
        this.clientId = clientId;
        this.returnUri = returnUri;
        this.keys = keys;
        this.clock = clock;
    }

    @Override public String issuer() { return issuer; }

    @Override
    public JsonNode client() {
        ObjectNode c = Jose.JSON.createObjectNode().put("client_id", clientId).put("name", "OfferMate");
        c.set("jwk", keys.agentJwk());
        c.putArray("redirect_uris").add(returnUri);
        return c;
    }

    @Override
    public Asked ask(ObjectNode payment, String state, String verifier) {
        Map<String, String> f = new LinkedHashMap<>();
        f.put("response_type", "code");
        f.put("redirect_uri", returnUri);
        f.put("state", state);
        f.put("code_challenge", Jose.b64(Jose.sha256(verifier.getBytes(StandardCharsets.US_ASCII))));
        f.put("code_challenge_method", "S256");
        f.put("authorization_details", Jose.JSON.createArrayNode().add(payment).toString());
        JsonNode r = form("/of/oauth/par", f, 201);
        String uri = r.path("request_uri").asText("");
        long lasts = r.path("expires_in").asLong();
        if (uri.isEmpty() || lasts < 1) throw new Ports.Unavailable("open-finance gateway: no request_uri in its answer");
        return new Asked(issuer + "/of/oauth/authorize?" + encode(Map.of("client_id", clientId, "request_uri", uri)), clock.getAsLong() + lasts * 1000);
    }

    @Override
    public Granted redeem(String code, String verifier) {
        JsonNode r = form("/of/oauth/token", Map.of("grant_type", "authorization_code", "code", code, "redirect_uri", returnUri, "code_verifier", verifier), 200);
        return new Granted(text(r, "grant_id"), text(r, "refresh_token"), text(r, "access_token"));
    }

    @Override
    public String session(String refresh) {
        return text(form("/of/oauth/token", Map.of("grant_type", "refresh_token", "refresh_token", refresh), 200), "access_token");
    }

    @Override
    public JsonNode mandates(String access) {
        return gateway.call("GET", "/of/v1/mandates", null, null, bound(access, false), FAST, 200).path("mandates");
    }

    @Override
    public JsonNode pay(String access, String key, ObjectNode payment) {
        return gateway.call("POST", "/of/v1/payments", payment, key, bound(access, true), FAST, 200, 201, 202, 422);
    }

    @Override
    public void end(String access, String grantId) {
        gateway.call("DELETE", "/of/v1/grants/" + grantId, null, null, bound(access, false), FAST, 200);
    }

    // ---- what each request carries -----------------------------------------------------------------------------------

    private JsonNode form(String path, Map<String, String> fields, int ok) {
        long now = clock.getAsLong() / 1000;
        ObjectNode a = Jose.JSON.createObjectNode().put("iss", clientId).put("sub", clientId).put("aud", issuer).put("iat", now).put("exp", now + 60).put("jti", once());
        Map<String, String> f = new LinkedHashMap<>(fields);
        f.put("client_assertion_type", "urn:ietf:params:oauth:client-assertion-type:jwt-bearer");
        f.put("client_assertion", Jose.signEs256(Jose.JSON.createObjectNode(), a, keys::signEs256));
        return gateway.send("POST", path, encode(f).getBytes(StandardCharsets.UTF_8), "application/x-www-form-urlencoded", null,
                (m, uri, body) -> Map.of("DPoP", proof(m, path, null)), FAST, ok);
    }

    private Clients.Signer bound(String access, boolean signed) {
        return (method, uri, body) -> {
            String path = uri.getRawPath(), auth = "DPoP " + access;
            Map<String, String> h = new LinkedHashMap<>();
            h.put("Authorization", auth);
            h.put("DPoP", proof(method, path, access));
            if (!signed) return h;
            String digest = WebBotAuth.contentDigest(body);
            String params = "(\"@method\" \"@target-uri\" \"authorization\" \"content-digest\");created=" + clock.getAsLong() / 1000 + ";keyid=\"" + Jose.thumbprint(keys.agentJwk()) + "\"";
            String base = "\"@method\": " + method + "\n\"@target-uri\": " + issuer + path + "\n\"authorization\": " + auth + "\n\"content-digest\": " + digest
                    + "\n\"@signature-params\": " + params;
            h.put("Content-Digest", digest);
            h.put("Signature-Input", "sig1=" + params);
            h.put("Signature", "sig1=:" + Base64.getEncoder().encodeToString(keys.signEs256(base.getBytes(StandardCharsets.UTF_8))) + ":");
            return h;
        };
    }

    private String proof(String method, String path, String access) {
        ObjectNode header = Jose.JSON.createObjectNode().put("typ", "dpop+jwt");
        header.set("jwk", keys.agentJwk());
        ObjectNode p = Jose.JSON.createObjectNode().put("htm", method).put("htu", issuer + path).put("iat", clock.getAsLong() / 1000).put("jti", once());
        if (access != null) p.put("ath", Jose.b64(Jose.sha256(access.getBytes(StandardCharsets.US_ASCII))));
        return Jose.signEs256(header, p, keys::signEs256);
    }

    private String once() {
        byte[] b = new byte[18];
        random.nextBytes(b);
        return Jose.b64(b);
    }

    private static String encode(Map<String, String> f) {
        return f.entrySet().stream().map(e -> e.getKey() + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8)).collect(Collectors.joining("&"));
    }

    private static String text(JsonNode r, String field) {
        String s = r.path(field).asText("");
        if (s.isEmpty()) throw new Ports.Unavailable("open-finance gateway: no " + field + " in its answer");
        return s;
    }
}
