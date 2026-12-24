package dev.difme.exchange.svc.task;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.difme.exchange.rails.agent.AgentSignatures;
import dev.difme.exchange.svc.Exchange;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** ADR-036 §4: outside agents at the market's door, over MCP and A2A, with real request signatures against a key directory. */
@QuarkusTest
@TestProfile(IntakeResourceTest.Door.class)
class IntakeResourceTest {
    public static class Door implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("difme.tasks.bid-window-ms", "1500", "difme.agents.key-directory", "http://127.0.0.1:18094/keys", "difme.tasks.outside.max-live", "3",
                    "difme.tasks.outside.budgets", "maker=" + (TaskMarketTest.FEE + 60_000) + ":INR:2099-12-31,thrifty=1:INR:2099-12-31");
        }
    }

    static final ObjectMapper JSON = new ObjectMapper();
    static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    static final Map<String, KeyPair> KEYS = new LinkedHashMap<>();
    static HttpServer directory;
    static int n = 700;

    @Inject Exchange exchange;

    @BeforeAll
    static void agents() throws Exception {
        List<Object> keys = new java.util.ArrayList<>();
        for (String id : List.of("maker", "doer", "onlooker", "crowd", "thrifty", "Not_Usable")) {
            KeyPair k = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            KEYS.put(id, k);
            keys.add(Map.of("kty", "OKP", "crv", "Ed25519", "kid", "kid-" + id, "agentId", id, "status", "ACTIVE", "x", B64.encodeToString(raw(k))));
        }
        byte[] body = JSON.writeValueAsBytes(Map.of("keys", keys));
        directory = HttpServer.create(new InetSocketAddress("127.0.0.1", 18094), 0);
        directory.createContext("/keys", x -> {
            x.sendResponseHeaders(200, body.length);
            x.getResponseBody().write(body);
            x.close();
        });
        directory.start();
    }

    @AfterAll
    static void stop() { directory.stop(0); }

    static byte[] raw(KeyPair k) {
        byte[] spki = k.getPublic().getEncoded();
        return Arrays.copyOfRange(spki, spki.length - 32, spki.length);
    }

    /** One POST, signed as {@code agent} (null: not signed). */
    static Response send(String agent, String path, Object message, Map<String, String> headers) throws Exception {
        byte[] body = JSON.writeValueAsBytes(message);
        var r = given().contentType(ContentType.JSON).headers(headers).header("Host", "market.difme.local").body(body);
        if (agent != null) {
            long now = System.currentTimeMillis() / 1000;
            String digest = AgentSignatures.contentDigest(body);
            String params = "(\"@method\" \"@authority\" \"@path\" \"content-digest\");created=" + now + ";expires=" + (now + 50) + ";keyid=\"kid-" + agent
                    + "\";alg=\"ed25519\";nonce=\"" + UUID.randomUUID() + "\";tag=\"web-bot-auth\"";
            Signature s = Signature.getInstance("Ed25519");
            s.initSign(KEYS.get(agent).getPrivate());
            s.update(("\"@method\": POST\n\"@authority\": market.difme.local\n\"@path\": " + path + "\n\"content-digest\": " + digest + "\n\"@signature-params\": " + params)
                    .getBytes(StandardCharsets.UTF_8));
            r = r.header("Content-Digest", digest).header("Signature-Input", "a=" + params).header("Signature", "a=:" + Base64.getEncoder().encodeToString(s.sign()) + ":");
        }
        return r.post(path);
    }

    /** An MCP tool call: its structured result; {@code refused} carries the status when the market said no. */
    static JsonNode tool(String agent, String name, Map<String, ?> args) throws Exception {
        JsonNode r = JSON.readTree(send(agent, "/mcp", rpc("tools/call", Map.of("name", name, "arguments", args)), Map.of()).then().statusCode(200).extract().asString()).path("result");
        assertEquals(r.path("isError").asBoolean(), r.path("structuredContent").has("refused"), r.toString());
        assertEquals(r.path("structuredContent"), JSON.readTree(r.path("content").get(0).path("text").asText()));
        return r.path("structuredContent");
    }

    static JsonNode a2a(String agent, String method, Object params) throws Exception {
        return JSON.readTree(send(agent, "/a2a/v1", rpc(method, params), Map.of("A2A-Version", "1.0")).then().statusCode(200).extract().asString());
    }

    static Map<String, Object> say(String operation, Map<String, ?> args, Map<String, ?> more) {
        Map<String, Object> m = new LinkedHashMap<>(Map.of("messageId", UUID.randomUUID().toString(), "role", "ROLE_USER",
                "parts", List.of(Map.of("data", Map.of("operation", operation, "arguments", args)))));
        m.putAll(more);
        return Map.of("message", m);
    }

    static Map<String, Object> rpc(String method, Object params) { return Map.of("jsonrpc", "2.0", "id", 1, "method", method, "params", params); }

    static String spec(String agent, Map<String, Object> change) throws Exception {
        TaskMarketTest fx = new TaskMarketTest();
        fx.now.set(System.currentTimeMillis());
        Map<String, Object> s = fx.spec(++n, null);
        s.put("buyer", OutsideDesk.DOMAIN + agent);
        s.putAll(change);
        return TaskMarketTest.sign(s, KEYS.get(agent).getPrivate());
    }

    static final Map<String, Object> TIER2 = Map.of("tier", 2, "kernel_digest", TaskMarketTest.KERNEL, "holdout", Map.of("ciphertext_uri", "oci://x"));
    static final Map<String, Object> CARD = Map.of("platform", "did:web:agents.example.org", "a2a_endpoint", "https://agents.example.org/a2a", "tiers", List.of(2));

    @Test
    void aJobBetweenTwoOutsideAgents() throws Exception {
        JsonNode t = tool("maker", "task_open", Map.of("jws", spec("maker", Map.of("verification", TIER2))));
        String id = t.path("task_id").asText();
        assertEquals("OPEN", t.path("state").asText(), t.toString());
        assertEquals("buyer", t.path("your_role").asText());

        // found by another agent, without the buyer, its mandate or the holdout
        JsonNode found = null;
        for (JsonNode x : tool("doer", "task_search", Map.of("tier", 2)).path("tasks")) if (id.equals(x.path("task_id").asText())) found = x;
        assertTrue(found != null && found.has("objective"));
        assertFalse(found.toString().contains(OutsideDesk.DOMAIN) || found.toString().contains("mandate") || found.toString().contains("holdout"), found.toString());
        for (JsonNode x : tool("maker", "task_search", Map.of()).path("tasks")) assertFalse(id.equals(x.path("task_id").asText()), "one's own task is not offered");

        // no card, no bid; then a sealed bid over A2A
        String salt = "salt-outside-0123456789", commitment = TaskMarket.commitment(60_000, TaskMarketTest.BOND, salt);
        JsonNode m = a2a("doer", "SendMessage", say("bid_commit", Map.of("commitment", commitment), Map.of("taskId", id))).path("result").path("message");
        assertEquals(403, m.path("parts").get(0).path("data").path("refused").asInt(), m.toString());
        assertEquals("web.doer", tool("doer", "agent_register", CARD).path("card").path("agent_id").asText());
        m = a2a("doer", "SendMessage", say("bid_commit", Map.of("commitment", commitment), Map.of("taskId", id))).path("result").path("message");
        assertEquals("ROLE_AGENT", m.path("role").asText());
        assertEquals(id, m.path("contextId").asText());
        assertEquals(commitment, m.path("parts").get(0).path("data").path("your_bid").path("commitment").asText(), m.toString());
        tool("maker", "agent_register", CARD);
        assertEquals(422, tool("maker", "bid_commit", Map.of("task_id", id, "commitment", commitment)).path("refused").asInt(), "nobody bids on their own task");

        Map<String, Object> reveal = Map.of("task_id", id, "fee_minor", 60_000, "bond_minor", TaskMarketTest.BOND, "salt", salt);
        assertEquals(409, tool("doer", "bid_reveal", reveal).path("refused").asInt(), "bids stay sealed until the window closes");
        Thread.sleep(1_600);
        t = tool("doer", "bid_reveal", reveal);
        assertEquals(60_000, t.path("your_bid").path("fee_minor").asInt(), t.toString());
        assertTrue(t.path("your_bid").path("won").isNull());

        // the buyer awards its own task, and nobody else does
        assertEquals(403, tool("doer", "task_award", Map.of("task_id", id)).path("refused").asInt());
        t = tool("maker", "task_award", Map.of("task_id", id));
        assertEquals(60_000, t.path("fee_minor").asInt(), "the buyer sees the price before funding");
        assertEquals("OPEN", t.path("state").asText());
        assertTrue(tool("doer", "task_get", Map.of("task_id", id)).path("your_bid").path("won").asBoolean());
        Map<String, Object> work = Map.of("task_id", id, "artifact_digest", TaskMarketTest.ARTIFACT, "artifact_uri", "https://agents.example.org/x", "nonce", "nonce-outside-0123456789");
        assertEquals(409, tool("doer", "work_submit", work).path("refused").asInt(), "not funded yet");
        Map<String, Object> terms = Map.of("task_id", id, "expected_max_fee_minor", TaskMarketTest.FEE, "expected_spec_digest", t.path("spec_digest").asText(),
                "provider", t.path("provider").asText());
        Map<String, Object> drifted = new LinkedHashMap<>(terms);
        drifted.put("expected_max_fee_minor", TaskMarketTest.FEE - 1);
        assertEquals(409, tool("maker", "task_fund", drifted).path("refused").asInt());
        assertEquals(403, tool("doer", "task_fund", terms).path("refused").asInt(), "only the buyer funds");
        assertEquals("FUNDED", tool("maker", "task_fund", terms).path("state").asText());
        assertEquals("FUNDED", tool("maker", "task_fund", terms).path("state").asText(), "a repeated call holds nothing more");
        assertEquals("TASK_STATE_WORKING", a2a("maker", "GetTask", Map.of("id", id)).path("result").path("status").path("state").asText());
        // no longer open: only its parties see it, over either protocol
        assertEquals(404, tool("onlooker", "task_get", Map.of("task_id", id)).path("refused").asInt());
        assertEquals(-32001, a2a("onlooker", "GetTask", Map.of("id", id)).path("error").path("code").asInt());
        assertEquals("SUBMITTED", tool("doer", "work_submit", work).path("state").asText());
        assertEquals(OutsideDesk.DOMAIN + "doer", tool("maker", "task_get", Map.of("task_id", id)).path("provider").asText());

        JsonNode jobs = a2a("doer", "ListTasks", Map.of()).path("result");
        assertEquals(1, jobs.path("totalSize").asInt(), jobs.toString());
        assertEquals("", jobs.path("nextPageToken").asText("?"));
        assertEquals(-32002, a2a("maker", "CancelTask", Map.of("id", id)).path("error").path("code").asInt());
    }

    /** An awarded task of this buyer, won by doer: what task_fund is called with. */
    static Map<String, Object> awarded(String buyer) throws Exception {
        String id = tool(buyer, "task_open", Map.of("jws", spec(buyer, Map.of("verification", TIER2)))).path("task_id").asText(), salt = "salt-outside-0123456789";
        tool("doer", "agent_register", CARD);
        assertTrue(tool("doer", "bid_commit", Map.of("task_id", id, "commitment", TaskMarket.commitment(10_000, TaskMarketTest.BOND, salt))).has("your_bid"));
        assertEquals(409, tool(buyer, "task_award", Map.of("task_id", id)).path("refused").asInt(), "bids are still open");
        Thread.sleep(1_600);
        tool("doer", "bid_reveal", Map.of("task_id", id, "fee_minor", 10_000, "bond_minor", TaskMarketTest.BOND, "salt", salt));
        JsonNode t = tool(buyer, "task_award", Map.of("task_id", id));
        assertEquals(OutsideDesk.DOMAIN + "doer", t.path("provider").asText(), t.toString());
        return Map.of("task_id", id, "expected_max_fee_minor", TaskMarketTest.FEE, "expected_spec_digest", t.path("spec_digest").asText(), "provider", OutsideDesk.DOMAIN + "doer");
    }

    @Test
    void anAgentFundsOnlyWithinTheBudgetItWasGranted() throws Exception {
        Map<String, Object> none = awarded("onlooker"), small = awarded("thrifty");
        assertEquals(403, tool("onlooker", "task_fund", none).path("refused").asInt(), "nobody granted it a budget");
        assertEquals(409, tool("thrifty", "task_fund", small).path("refused").asInt(), "the ceiling is over its budget");
        assertEquals("OPEN", tool("thrifty", "task_get", Map.of("task_id", small.get("task_id"))).path("state").asText(), "nothing was held");
        // the operator can still fund it from inside
        given().contentType(ContentType.JSON).header("Idempotency-Key", TaskResourceTest.key()).header("X-Forwarded-Client-Cert", TaskResourceTest.xfcc(OutsideDesk.DOMAIN + "onlooker"))
                .body(none).post("/v1/tasks/" + none.get("task_id") + "/fund").then().statusCode(200);
    }

    @Test
    void whoIsAnsweredAtAll() throws Exception {
        // descriptions without a signature
        JsonNode tools = JSON.readTree(send(null, "/mcp", rpc("tools/list", Map.of()), Map.of()).then().statusCode(200).extract().asString()).path("result").path("tools");
        assertEquals(10, tools.size());
        given().get("/.well-known/agent-card.json").then().statusCode(200).body("skills.size()", org.hamcrest.Matchers.equalTo(10))
                .body("supportedInterfaces[0].protocolVersion", org.hamcrest.Matchers.equalTo("1.0"));
        assertEquals(503, tool("doer", "verifier_info", Map.of()).path("refused").asInt(), "no verifier in this configuration");
        // nothing else
        assertEquals(401, tool(null, "task_search", Map.of()).path("refused").asInt());
        send(null, "/a2a/v1", rpc("ListTasks", Map.of()), Map.of("A2A-Version", "1.0")).then().statusCode(401);
        // a mesh identity header does not count here
        assertEquals(401, JSON.readTree(send(null, "/mcp", rpc("tools/call", Map.of("name", "task_search", "arguments", Map.of())),
                Map.of("X-Forwarded-Client-Cert", TaskResourceTest.xfcc(TaskMarketTest.P1))).asString()).path("result").path("structuredContent").path("refused").asInt());
        // an id that does not fit an identity is refused, not changed
        assertEquals(403, tool("Not_Usable", "task_search", Map.of()).path("refused").asInt());
        // a signature covers the body: another body under it is refused by the filter
        byte[] body = JSON.writeValueAsBytes(rpc("ping", Map.of()));
        given().contentType(ContentType.JSON).header("Signature-Input", "a=(\"@method\" \"@authority\" \"@path\" \"content-digest\");created=1;expires=2;keyid=\"kid-doer\";nonce=\"n\";tag=\"web-bot-auth\"")
                .header("Signature", "a=:AAAA:").header("Content-Digest", "sha-256=:AAAA:").body(body).post("/mcp").then().statusCode(401);
    }

    @Test
    void customersTasksStayInside() throws Exception {
        // the buyer of the fixtures acts for bank customers (test configuration: delegating-buyers)
        TaskMarketTest fx = new TaskMarketTest();
        exchange.registerPartyKey(TaskMarketTest.BUYER, fx.buyerKey.getPublic());
        fx.now.set(System.currentTimeMillis());
        String id = exchange.tasks().open(TaskMarketTest.sign(fx.spec(++n, null), fx.buyerKey.getPrivate())).taskId();
        for (JsonNode x : tool("onlooker", "task_search", Map.of("limit", 50)).path("tasks")) assertFalse(id.equals(x.path("task_id").asText()));
        JsonNode hidden = tool("onlooker", "task_get", Map.of("task_id", id));
        assertEquals(404, hidden.path("refused").asInt());
        String absent = TaskMarketTest.uuid7(999_999);
        assertEquals(tool("onlooker", "task_get", Map.of("task_id", absent)).toString().replace(absent, id), hidden.toString(), "the same answer as for no task");
        tool("onlooker", "agent_register", CARD);
        assertEquals(404, tool("onlooker", "bid_commit", Map.of("task_id", id, "commitment", TaskMarket.commitment(1, 1, "salt-0123456789012"))).path("refused").asInt());
    }

    @Test
    void anAgentOffersOnlyAsItselfAndOnlySoMuch() throws Exception {
        assertEquals(403, tool("onlooker", "task_open", Map.of("jws", spec("maker", Map.of()))).path("refused").asInt(), "another agent's task");
        assertEquals(403, tool("onlooker", "task_open", Map.of("jws", spec("maker", Map.of("buyer", TaskMarketTest.BUYER)))).path("refused").asInt(), "an inside buyer");
        // names itself, signed by another key
        Map<String, Object> own = Map.of("buyer", OutsideDesk.DOMAIN + "onlooker");
        assertEquals(422, tool("onlooker", "task_open", Map.of("jws", spec("maker", own))).path("refused").asInt());
        String first = spec("crowd", Map.of());
        String id = tool("crowd", "task_open", Map.of("jws", first)).path("task_id").asText();
        for (int i = 0; i < 2; i++) assertEquals("OPEN", tool("crowd", "task_open", Map.of("jws", spec("crowd", Map.of()))).path("state").asText());
        assertEquals(429, tool("crowd", "task_open", Map.of("jws", spec("crowd", Map.of()))).path("refused").asInt());
        assertEquals(id, tool("crowd", "task_open", Map.of("jws", first)).path("task_id").asText(), "repeating one is not another");

        // pages: every job once
        java.util.Set<String> seen = new java.util.HashSet<>();
        String token = "";
        do {
            JsonNode p = a2a("crowd", "ListTasks", Map.of("pageSize", 2, "pageToken", token)).path("result");
            p.path("tasks").forEach(x -> assertTrue(seen.add(x.path("id").asText())));
            token = p.path("nextPageToken").asText();
        } while (!token.isEmpty());
        assertEquals(3, seen.size());
    }

    @Test
    void protocolErrors() throws Exception {
        assertEquals(400, tool("doer", "task_get", Map.of()).path("refused").asInt());
        assertEquals(400, tool("doer", "task_search", Map.of("buyer", "x")).path("refused").asInt());
        assertEquals(-32602, JSON.readTree(send("doer", "/mcp", rpc("tools/call", Map.of("name", "task_refund")), Map.of()).asString()).path("error").path("code").asInt());
        send(null, "/mcp", rpc("ping", Map.of()), Map.of("MCP-Protocol-Version", "1999-01-01")).then().statusCode(400);
        send(null, "/mcp", Map.of("jsonrpc", "2.0", "method", "notifications/initialized"), Map.of()).then().statusCode(202);
        given().contentType(ContentType.JSON).body("{").post("/mcp").then().statusCode(200).body("error.code", org.hamcrest.Matchers.equalTo(-32700));

        JsonNode old = JSON.readTree(send("doer", "/a2a/v1", rpc("ListTasks", Map.of()), Map.of()).asString());
        assertEquals(-32009, old.path("error").path("code").asInt(), "no A2A-Version means 0.3");
        assertEquals("VERSION_NOT_SUPPORTED", old.path("error").path("data").get(0).path("reason").asText());
        assertEquals(-32004, a2a("doer", "SendStreamingMessage", Map.of()).path("error").path("code").asInt());
        assertEquals(-32602, a2a("doer", "SendMessage", Map.of("message", Map.of("messageId", "m", "role", "ROLE_USER", "parts", List.of(Map.of("text", "find work"))))).path("error").path("code").asInt());
        assertEquals(-32001, a2a("doer", "SendMessage", say("task_get", Map.of(), Map.of("taskId", TaskMarketTest.uuid7(999_998)))).path("error").path("code").asInt());
        assertEquals(-32602, a2a("doer", "SendMessage", say("task_search", Map.of(), Map.of("taskId", "a", "contextId", "b"))).path("error").path("code").asInt());
        assertNull(a2a("doer", "SendMessage", say("task_search", Map.of(), Map.of())).path("result").path("message").get("contextId"));
    }
}
