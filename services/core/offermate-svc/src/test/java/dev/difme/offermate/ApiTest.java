package dev.difme.offermate;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.offermate.agent.Orders;
import dev.difme.offermate.jose.Jose;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Identity, ownership, idempotency, strict bodies, the allowance's life and the operator's catalogue. */
@QuarkusTest
class ApiTest {
    @Inject World world;
    @Inject Orders orders;

    @BeforeEach
    void reset() {
        world.reset();
        orders.kicker(id -> {});
    }

    @Test
    void everyCallNeedsTheCustomerTheEdgeSet() {
        given().get("/v1/offermate/me").then().statusCode(401).body("error", org.hamcrest.Matchers.notNullValue());
        given().header("X-Difme-Customer", "../admin").get("/v1/offermate/me").then().statusCode(401);
        given().header("X-Difme-Customer", "a".repeat(129)).get("/v1/offermate/orders").then().statusCode(401);
        Shopper s = new Shopper();
        s.get("/me").then().statusCode(200).body("phoneMasked", org.hamcrest.Matchers.equalTo("+91 ••••••3210")).body("devCluster", org.hamcrest.Matchers.equalTo(true));
    }

    @Test
    void writesAreIdempotentAndBodiesStrict() throws Exception {
        Shopper s = new Shopper();
        String body = Jose.JSON.valueToTree(Map.of("label", "Work", "name", "Asha", "line", "2 Residency Road", "city", "Bengaluru", "pincode", "560025",
                "phone", "9876543210")).toString();
        s.as().body(body).post("/v1/offermate/addresses").then().statusCode(400);              // no Idempotency-Key
        String key = UUID.randomUUID().toString();
        String first = s.as().header("Idempotency-Key", key).body(body).post("/v1/offermate/addresses").then().statusCode(201).extract().asString();
        String again = s.as().header("Idempotency-Key", key).body(body).post("/v1/offermate/addresses").then().statusCode(201).extract().asString();
        assertEquals(first, again);
        assertEquals(1, s.json(s.get("/addresses"), 200).size());
        s.as().header("Idempotency-Key", key).body(body.replace("Asha", "Ravi")).post("/v1/offermate/addresses").then().statusCode(422);
        // the same key is the customer's own: another customer's request with it is theirs
        Shopper other = new Shopper();
        other.as().header("Idempotency-Key", key).body(body).post("/v1/offermate/addresses").then().statusCode(201);

        s.post("/addresses", body.replace("\"city\"", "\"admin\":true,\"city\"")).then().statusCode(400);
        s.post("/runs", "{\"text\":\"phone\",\"riskScore\":999}").then().statusCode(400);
        s.post("/addresses", Map.of("label", "Castle", "name", "A", "line", "x", "city", "y", "pincode", "012345", "phone", "123"))
                .then().statusCode(422).body("problems.size()", org.hamcrest.Matchers.equalTo(3));      // label, pincode, phone
        s.post("/notices/read", "{\"x\":1}").then().statusCode(400);
    }

    @Test
    void nothingOfOneShopperIsAnothers() throws Exception {
        Shopper a = new Shopper(), b = new Shopper();
        String allowance = a.allowance(10_000_000, 20_000_000);
        String home = a.address();
        JsonNode run = a.json(a.post("/runs", Map.of("productId", "p1")), 201);
        String rid = run.path("id").asText();
        a.json(a.post("/runs/" + rid + "/choice", Map.of("routeId", run.path("recommended").asText())), 200);
        a.json(a.get("/runs/" + rid), 200);
        JsonNode draft = a.json(a.post("/runs/" + rid + "/approval/draft", Map.of("addressId", home)), 201);
        String oid = draft.path("closedMandateId").asText();

        b.get("/runs/" + rid).then().statusCode(404);
        b.post("/runs/" + rid + "/choice", Map.of("routeId", "x")).then().statusCode(404);
        b.post("/runs/" + rid + "/approval/draft", Map.of("addressId", home)).then().statusCode(404);
        b.post("/runs/" + rid + "/approval", Map.of("proof", Shopper.proof("approve", allowance, draft.path("digest").asText()))).then().statusCode(404);
        a.json(a.post("/runs/" + rid + "/approval", Map.of("proof", Shopper.proof("approve", allowance, draft.path("digest").asText()))), 200);
        orders.carry(oid);

        b.get("/orders/" + oid).then().statusCode(404);
        b.get("/orders/" + oid + "/evidence").then().statusCode(404);
        b.post("/orders/" + oid + "/sim/delivery", null).then().statusCode(404);
        b.post("/orders/" + oid + "/returns", Map.of("fractionBps", 10_000)).then().statusCode(404);
        b.delete("/addresses/" + home).then().statusCode(404);
        b.post("/addresses/" + home + "/default", null).then().statusCode(404);
        b.post("/allowance/" + allowance + "/revoke", Map.of("proof", Shopper.proof("revoke", allowance, null))).then().statusCode(404);
        assertTrue(b.json(b.get("/orders"), 200).isEmpty());
        assertTrue(b.json(b.get("/runs"), 200).isEmpty());
        assertTrue(b.json(b.get("/addresses"), 200).isEmpty());
        assertTrue(b.json(b.get("/allowance"), 200).path("allowance").isNull());
        // and A still has all of it
        assertEquals("PLACED", a.json(a.get("/orders/" + oid), 200).path("state").asText());
        assertTrue(b.json(b.get("/notices"), 200).isEmpty());
    }

    @Test
    void theAllowanceIsTheShoppersOwnSignedMandate() throws Exception {
        Shopper s = new Shopper();
        s.post("/allowance/drafts", Map.of("perOrderMaxMinor", 100_000, "monthlyMaxMinor", 50_000, "validDays", 30, "holder", s.holder()))
                .then().statusCode(422);
        ObjectNode wrongIss = s.holder().put("iss", "urn:ietf:params:oauth:jwk-thumbprint:sha-256:AAAA");
        s.post("/allowance/drafts", Map.of("perOrderMaxMinor", 100_000, "monthlyMaxMinor", 500_000, "validDays", 30, "holder", wrongIss))
                .then().statusCode(422);
        ObjectNode priv = s.holder();
        ((ObjectNode) priv.path("jwk")).put("d", "secret");
        s.post("/allowance/drafts", Map.of("perOrderMaxMinor", 100_000, "monthlyMaxMinor", 500_000, "validDays", 30, "holder", priv))
                .then().statusCode(422);

        JsonNode d = s.json(s.post("/allowance/drafts", Map.of("perOrderMaxMinor", 100_000, "monthlyMaxMinor", 500_000, "validDays", 45,
                "holder", s.holder())), 201);
        String id = d.path("mandateId").asText();
        JsonNode m = d.path("mandate");
        assertEquals("difme.mandate.open.v1", m.path("type").asText());
        assertEquals("https://schemas.difme.local/difme.action.purchase.v1.json", m.path("action_schema").asText());
        assertEquals("passkey", m.path("step_up_triggers").path(0).asText());
        assertEquals(1_000_000, m.path("policy_constraints").path("cap_minor").asLong(), "two months of 45 days' validity");
        assertEquals("exchange:fr01-buy", m.path("policy_constraints").path("allowed_counterparties").path(0).asText());
        assertEquals(43, m.path("principals").path("human").path("foundational_vc_digest").asText().length());
        assertFalse(m.toString().contains(s.sub), "the mandate names the shopper only by a salted digest");
        assertTrue(Jose.thumbprint(m.path("cnf").path("jwk")).equals(Jose.thumbprint(m.path("principals").path("agent").path("agent_jwk"))));

        ObjectNode tampered = m.deepCopy();
        ((ObjectNode) tampered.path("policy_constraints")).put("max_order_minor", 99_000_000);
        s.post("/allowance", Map.of("mandateId", id, "jws", s.sign(tampered), "proof", Shopper.proof("register", id, Jose.digest(tampered))))
                .then().statusCode(422);
        s.post("/allowance", Map.of("mandateId", id, "jws", s.sign(m), "proof",
                Map.of("action", "register", "subject", id, "eventJws", "s", "deviceEat", "s", "simulated", true))).then().statusCode(403);
        JsonNode a = s.json(s.post("/allowance", Map.of("mandateId", id, "jws", s.sign(m), "proof", Shopper.proof("register", id, Jose.digest(m)))), 200);
        assertEquals("ACTIVE", a.path("status").asText());
        assertEquals(0, a.path("spentMinor").asLong());
        s.post("/allowance/drafts", Map.of("perOrderMaxMinor", 100_000, "monthlyMaxMinor", 500_000, "validDays", 30, "holder", s.holder()))
                .then().statusCode(409);

        JsonNode revoked = s.json(s.post("/allowance/" + id + "/revoke", Map.of("proof", Shopper.proof("revoke", id, null))), 200);
        assertEquals("REVOKED", revoked.path("status").asText());
        assertTrue(world.revoked.contains(id));
        assertEquals("NEEDS_ALLOWANCE", s.json(s.post("/runs", Map.of("productId", "p1")), 201).path("state").asText());
    }

    @Test
    void theOperatorKeepsTheCatalogue() throws Exception {
        given().get("/v1/operator/offermate/catalog").then().statusCode(401);
        JsonNode c = Jose.JSON.readTree(given().header("X-Difme-Operator", "ops-1").get("/v1/operator/offermate/catalog").then().statusCode(200).extract().asString());
        assertTrue(c.has("sample"));
        ObjectNode bad = c.deepCopy();
        ((ObjectNode) bad.path("offers").path(0)).put("store", "nowhere");
        given().header("X-Difme-Operator", "ops-1").contentType("application/json").body(bad.toString()).put("/v1/operator/offermate/catalog")
                .then().statusCode(422);
        String saved = given().header("X-Difme-Operator", "ops-1").contentType("application/json").body(c.toString()).put("/v1/operator/offermate/catalog")
                .then().statusCode(200).extract().asString();
        assertFalse(Jose.JSON.readTree(saved).path("sample").asBoolean());
        // a real catalogue is large; a shopper's request is not. And an agent of the operator may read, not change
        String large = c + " ".repeat(200_000);
        given().header("X-Difme-Operator", "ops-1").contentType("application/json").body(large).put("/v1/operator/offermate/catalog").then().statusCode(200);
        given().contentType("application/json").body(large).post("/v1/offermate/addresses").then().statusCode(413);
        given().header("X-Difme-Operator", "ops-1").header("X-Difme-Acting", "agent-1").contentType("application/json").body(c.toString()).put("/v1/operator/offermate/catalog").then().statusCode(403);
        Shopper s = new Shopper();
        assertFalse(s.json(s.get("/catalog"), 200).path("sample").asBoolean());
    }
}
