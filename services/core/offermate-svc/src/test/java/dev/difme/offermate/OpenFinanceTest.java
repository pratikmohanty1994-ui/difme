package dev.difme.offermate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.difme.offermate.jose.Jose;
import dev.difme.offermate.ports.Clients;
import dev.difme.offermate.ports.OpenFinance;
import dev.difme.offermate.ports.Ports;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.Signature;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** What OfferMate sends the open-finance gateway and the commerce engine, checked as those check it (ADR-040, ADR-043). */
class OpenFinanceTest {
    private static final String ISS = "https://bank.example";
    private final Ports.Keys keys = new World().keys();
    private final List<String> seen = new ArrayList<>();
    private HttpServer server;
    private String base;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        server.start();
    }

    @AfterEach
    void stop() { server.stop(0); }

    private static void answer(HttpExchange e, int status, String body) throws java.io.IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        e.getResponseHeaders().set("Content-Type", "application/json");
        e.sendResponseHeaders(status, b.length);
        e.getResponseBody().write(b);
        e.close();
    }

    private boolean signed(byte[] input, byte[] signature) throws Exception {
        Signature s = Signature.getInstance("SHA256withECDSAinP1363Format");
        s.initVerify(Jose.key(keys.agentJwk()));
        s.update(input);
        return s.verify(signature);
    }

    private JsonNode verified(String jws) throws Exception {
        int dot = jws.lastIndexOf('.');
        assertTrue(signed(jws.substring(0, dot).getBytes(StandardCharsets.US_ASCII), Jose.unb64(jws.substring(dot + 1))));
        return Jose.payload(jws);
    }

    private JsonNode proof(HttpExchange e, String path, String token) throws Exception {
        String jws = e.getRequestHeaders().getFirst("DPoP");
        JsonNode h = Jose.JSON.readTree(Jose.unb64(jws.split("\\.")[0])), p = verified(jws);
        assertEquals("dpop+jwt", h.path("typ").asText());
        assertEquals(keys.agentJwk(), h.path("jwk"));
        assertEquals(e.getRequestMethod() + " " + ISS + path, p.path("htm").asText() + " " + p.path("htu").asText());
        assertEquals(token == null ? "" : Jose.b64(Jose.sha256(token.getBytes())), p.path("ath").asText());
        assertTrue(p.path("jti").asText().length() >= 16);
        return p;
    }

    private void on(String path, Handler h) {
        server.createContext(path, e -> {
            try {
                h.handle(e);
            } catch (Throwable t) {
                seen.add(t.toString());
                answer(e, 400, "{\"error\":\"test\"}");
            }
        });
    }

    interface Handler { void handle(HttpExchange e) throws Exception; }

    @Test
    void theBanksGateway() throws Exception {
        on("/of/oauth/par", e -> {
            Map<String, String> f = form(e);
            proof(e, "/of/oauth/par", null);
            JsonNode a = verified(f.get("client_assertion"));
            assertEquals("offermate offermate " + ISS, String.join(" ", a.path("iss").asText(), a.path("sub").asText(), a.path("aud").asText()));
            assertTrue(a.path("exp").asLong() - a.path("iat").asLong() <= 300);
            assertEquals(Jose.b64(Jose.sha256("v".repeat(43).getBytes())) + " S256 code s1", String.join(" ", f.get("code_challenge"), f.get("code_challenge_method"), f.get("response_type"), f.get("state")));
            assertEquals("[{\"type\":\"payment_initiation\"}]", f.get("authorization_details"));
            answer(e, 201, "{\"request_uri\":\"urn:x:1\",\"expires_in\":300}");
        });
        on("/of/oauth/token", e -> {
            Map<String, String> f = form(e);
            proof(e, "/of/oauth/token", null);
            if ("gone".equals(f.get("refresh_token"))) answer(e, 400, "{\"error\":\"invalid_grant\"}");
            else answer(e, 200, "{\"access_token\":\"at\",\"refresh_token\":\"rt\",\"grant_id\":\"g1\"}");
        });
        on("/of/v1/payments", e -> {
            byte[] body = e.getRequestBody().readAllBytes();
            proof(e, "/of/v1/payments", "at");
            String digest = "sha-256=:" + Base64.getEncoder().encodeToString(Jose.sha256(body)) + ":", input = e.getRequestHeaders().getFirst("Signature-Input"), sig = e.getRequestHeaders().getFirst("Signature");
            assertEquals(digest, e.getRequestHeaders().getFirst("Content-Digest"));
            assertTrue(input.contains("keyid=\"" + Jose.thumbprint(keys.agentJwk()) + "\""));
            String b = "\"@method\": POST\n\"@target-uri\": " + ISS + "/of/v1/payments\n\"authorization\": DPoP at\n\"content-digest\": " + digest + "\n\"@signature-params\": " + input.substring(5);
            assertTrue(signed(b.getBytes(), Base64.getDecoder().decode(sig.substring(6, sig.length() - 1))));
            answer(e, 202, "{\"state\":\"HELD\",\"payment_id\":\"" + e.getRequestHeaders().getFirst("Idempotency-Key") + "\"}");
        });
        OpenFinance f = new OpenFinance(base, ISS, "offermate", "https://app.example/bills", keys, System::currentTimeMillis);
        var asked = f.ask(Jose.JSON.createObjectNode().put("type", "payment_initiation"), "s1", "v".repeat(43));
        assertEquals(List.of(), seen);
        assertTrue(asked.url().startsWith(ISS + "/of/oauth/authorize?") && asked.url().contains("request_uri=urn%3Ax%3A1"));
        assertEquals("g1", f.redeem("c", "v".repeat(43)).grantId());
        JsonNode p = f.pay(f.session("rt"), "bill-key", Jose.JSON.createObjectNode().put("amount_minor", 1));
        assertEquals(List.of(), seen);
        assertEquals("HELD bill-key", p.path("state").asText() + " " + p.path("payment_id").asText());
        assertEquals("invalid_grant", assertThrows(Ports.Refused.class, () -> f.session("gone")).reason());
    }

    @Test
    void theCommerceEngine() throws Exception {
        int[] calls = {0};
        on("/mcp", e -> {
            JsonNode q = Jose.JSON.readTree(e.getRequestBody().readAllBytes());
            assertTrue(e.getRequestHeaders().getFirst("Signature-Input").contains("tag=\"agent-payer-auth\""));
            if (calls[0]++ == 0) answer(e, 401, "{\"error\":\"agent_key_unknown\"}");
            else if (q.at("/params/name").asText().equals("biller_list")) answer(e, 200, "{\"result\":{\"isError\":false,\"structuredContent\":{\"billers\":[{\"biller_id\":\"a\"}]}}}");
            else if (q.at("/params/arguments/account").asText().equals("down")) answer(e, 200, "{\"result\":{\"isError\":true,\"structuredContent\":{\"error\":\"unavailable\"}}}");
            else answer(e, 200, "{\"result\":{\"isError\":true,\"structuredContent\":{\"error\":\"nothing_due\"}}}");
        });
        int[] filed = {0};
        Ports.Billing b = Clients.billing(base, keys, () -> filed[0]++);
        assertEquals("a", b.billers().path(0).path("biller_id").asText());
        assertEquals(1, filed[0], "its key was filed when the engine didn't know it");
        assertEquals("nothing_due", assertThrows(Ports.Refused.class, () -> b.fetch("a", "PW1")).reason());
        assertThrows(Ports.Unavailable.class, () -> b.fetch("a", "down"));
        assertEquals(List.of(), seen);
    }

    private static Map<String, String> form(HttpExchange e) throws Exception {
        return Arrays.stream(new String(e.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).split("&")).map(x -> x.split("=", 2))
                .collect(Collectors.toMap(x -> x[0], x -> URLDecoder.decode(x[1], StandardCharsets.UTF_8)));
    }
}
