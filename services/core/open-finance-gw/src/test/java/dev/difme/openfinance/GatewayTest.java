package dev.difme.openfinance;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.exchange.rails.A2AMandateRail;
import dev.difme.openfinance.core.Grants;
import dev.difme.openfinance.fapi.HttpSignatures;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Jcs;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import dev.difme.vc.store.Ids;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The gateway end to end over HTTP, as an agent and a customer use it. */
@QuarkusTest
class GatewayTest {
    static final String ISS = "https://openfinance.difme.local", BACK = "https://agent.example/cb";
    static final String READ = "[{\"type\":\"account_read\",\"datatypes\":[\"balances\"]}]";

    @Inject A2AMandateRail rail;
    @Inject Grants grants;
    @Inject dev.difme.openfinance.core.Actions actions;

    @AfterEach void railUp() { Fakes.railDown = false; }

    static long now() { return System.currentTimeMillis() / 1000; }

    static String pay(String mode) {
        return "[{\"type\":\"payment_initiation\",\"mode\":\"" + mode + "\",\"rail\":\"recurring\",\"payee\":\"grocer\",\"category\":\"groceries\",\"currency\":\"INR\","
                + "\"per_payment_minor\":50000,\"per_period_minor\":100000,\"period\":\"month\",\"period_count\":10,\"total_minor\":300000,\"not_after\":" + (now() + 86400 * 30) + "}]";
    }

    static JsonNode json(Response r) {
        try {
            return Jwk.JSON.readTree(r.asString());
        } catch (java.io.IOException e) { throw new AssertionError(r.asString(), e); }
    }

    static ObjectNode obj() { return Jwk.JSON.createObjectNode(); }

    static String jws(Fakes.Key k, ObjectNode header, ObjectNode payload) {
        String in = B64.enc(header.put("alg", "ES256").toString().getBytes(StandardCharsets.UTF_8)) + "." + B64.enc(payload.toString().getBytes(StandardCharsets.UTF_8));
        return in + "." + B64.enc(k.signer().sign(in.getBytes(StandardCharsets.US_ASCII)));
    }

    // ---- the customer ----

    static final class Customer {
        final String id = "cust-" + Ids.secret(6).replace('_', 'a');
        Fakes.Key key = Fakes.es256(null);

        RequestSpecification in() { return given().header("X-Difme-Investor", id).header("X-Difme-Account", id).contentType("application/json"); }

        ObjectNode yes(JsonNode asked) {
            JsonNode s = asked.path("statement");
            assertEquals(B64.enc(B64.sha256(Jcs.canonicalize(s).getBytes(StandardCharsets.UTF_8))), asked.path("digest").asText(), "the customer signs what they were shown");
            String subject = s.path(s.has("approval_id") ? "approval_id" : "hold_id").asText();
            ObjectNode d = obj().put("approve", true);
            d.set("holder_jwk", key.jwk());
            d.putObject("surface_event").put("device_eat", "eat").put("event_jws", jws(key, obj(), obj().put("action", asked.path("action").asText())
                    .put("mandate_id", subject).put("digest", asked.path("digest").asText()).put("jti", Ids.secret(16))));
            return d;
        }

        JsonNode open(String client, String uri) {
            Response r = in().body(obj().put("client_id", client).put("request_uri", uri).toString()).post("/of/v1/customer/approvals");
            assertEquals(200, r.statusCode(), r.asString());
            return json(r);
        }

        Response decide(JsonNode asked, ObjectNode d) {
            return in().body(d.toString()).post("/of/v1/customer/approvals/" + asked.path("statement").path("approval_id").asText() + "/decision");
        }

        JsonNode holds() { return json(in().get("/of/v1/customer/holds")).path("holds"); }

        Response answer(JsonNode hold, ObjectNode d) {
            return in().body(d.toString()).post("/of/v1/customer/holds/" + hold.path("statement").path("hold_id").asText() + "/decision");
        }
    }

    // ---- the agent ----

    static final class Agent {
        final String id = "agent-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        final Fakes.Key key = Fakes.es256(null), dpop = Fakes.es256(null);
        final String verifier = Ids.secret(32);
        String access, refresh, grant, code;

        Agent() {
            ObjectNode b = obj().put("name", "Test agent");
            b.set("jwk", key.jwk());
            b.putArray("redirect_uris").add(BACK);
            given().contentType("application/json").body(b.toString()).put("/internal/clients/" + id).then().statusCode(200);
        }

        String assertion(String aud) {
            return jws(key, obj(), obj().put("iss", id).put("sub", id).put("aud", aud).put("exp", now() + 60).put("jti", Ids.secret(16)));
        }

        String proof(Fakes.Key k, String method, String path, String token) {
            ObjectNode h = obj().put("typ", "dpop+jwt"), p = obj().put("htm", method).put("htu", ISS + path).put("iat", now()).put("jti", Ids.secret(16));
            h.set("jwk", k.jwk());
            if (token != null) p.put("ath", B64.sha256b64(token));
            return jws(k, h, p);
        }

        RequestSpecification form(String path) {
            return given().contentType("application/x-www-form-urlencoded").header("DPoP", proof(dpop, "POST", path, null))
                    .formParam("client_assertion_type", "urn:ietf:params:oauth:client-assertion-type:jwt-bearer").formParam("client_assertion", assertion(ISS));
        }

        Response push(String details, String action, String grantId) {
            RequestSpecification f = form("/of/oauth/par").formParam("response_type", "code").formParam("redirect_uri", BACK).formParam("state", "s 1")
                    .formParam("code_challenge", B64.sha256b64(verifier)).formParam("code_challenge_method", "S256").formParam("authorization_details", details);
            if (action != null) f.formParam("grant_management_action", action);
            if (grantId != null) f.formParam("grant_id", grantId);
            return f.post("/of/oauth/par");
        }

        Response redeem() {
            return form("/of/oauth/token").formParam("grant_type", "authorization_code").formParam("code", code).formParam("redirect_uri", BACK)
                    .formParam("code_verifier", verifier).post("/of/oauth/token");
        }

        Response renew() { return form("/of/oauth/token").formParam("grant_type", "refresh_token").formParam("refresh_token", refresh).post("/of/oauth/token"); }

        /** The whole way: ask, the customer agrees, tokens. Returns what the customer was shown. */
        JsonNode obtain(Customer c, String details, String action, String grantId) {
            Response p = push(details, action, grantId);
            assertEquals(201, p.statusCode(), p.asString());
            JsonNode asked = c.open(id, json(p).path("request_uri").asText());
            Response d = c.decide(asked, c.yes(asked));
            assertEquals(200, d.statusCode(), d.asString());
            Map<String, String> q = query(json(d).path("redirect").asText());
            assertEquals("s 1", q.get("state"));
            assertEquals(ISS, q.get("iss"));
            code = q.get("code");
            Response t = redeem();
            assertEquals(200, t.statusCode(), t.asString());
            access = json(t).path("access_token").asText();
            refresh = json(t).path("refresh_token").asText();
            grant = json(t).path("grant_id").asText();
            return asked;
        }

        Response get(String path) { return given().header("Authorization", "DPoP " + access).header("DPoP", proof(dpop, "GET", path, access)).get(path); }

        Map<String, String> signed(String path, String body) {
            String auth = "DPoP " + access, cd = HttpSignatures.digest(body.getBytes(StandardCharsets.UTF_8));
            String params = "(\"@method\" \"@target-uri\" \"authorization\" \"content-digest\");created=" + now() + ";keyid=\"" + Jwk.thumbprint(key.jwk()) + "\"";
            String base = "\"@method\": POST\n\"@target-uri\": " + ISS + path + "\n\"authorization\": " + auth + "\n\"content-digest\": " + cd + "\n\"@signature-params\": " + params;
            Map<String, String> h = new HashMap<>();
            h.put("Authorization", auth);
            h.put("DPoP", proof(dpop, "POST", path, access));
            h.put("Content-Digest", cd);
            h.put("Signature-Input", "a=" + params);
            h.put("Signature", "a=:" + Base64.getEncoder().encodeToString(key.signer().sign(base.getBytes(StandardCharsets.UTF_8))) + ":");
            return h;
        }

        Response post(String path, String idem, ObjectNode body) {
            return given().headers(signed(path, body.toString())).header("Idempotency-Key", idem).contentType("application/json").body(body.toString().getBytes(StandardCharsets.UTF_8)).post(path);
        }

        Response pay(String idem, long amount, String payee) {
            return post("/of/v1/payments", idem, obj().put("mandate_id", mandate()).put("amount_minor", amount).put("payee", payee).put("category", "groceries"));
        }

        String mandate() { return json(get("/of/v1/mandates")).path("mandates").path(0).path("mandate_id").asText(); }
    }

    static Map<String, String> query(String url) {
        Map<String, String> q = new HashMap<>();
        for (String p : url.substring(url.indexOf('?') + 1).split("&")) q.put(p.substring(0, p.indexOf('=')), URLDecoder.decode(p.substring(p.indexOf('=') + 1), StandardCharsets.UTF_8));
        return q;
    }

    static void error(int status, String code, Response r) {
        assertEquals(status, r.statusCode(), r.asString());
        assertEquals(code, json(r).path("error").asText(), r.asString());
    }

    // ---- the tests ----

    @Test void readGrantReadsAndNeverWrites() {
        Customer c = new Customer();
        Agent a = new Agent();
        JsonNode asked = a.obtain(c, READ, null, null);
        assertEquals("read", asked.path("statement").path("level").asText());
        Response r = a.get("/of/v1/accounts/balances");
        assertEquals(200, r.statusCode(), r.asString());
        assertEquals("acc-" + c.id, json(r).path("balances").path(0).path("account_ref").asText());
        error(403, "insufficient_scope", a.get("/of/v1/accounts/acc-" + c.id + "/transactions")); // not asked for
        error(403, "insufficient_scope", a.post("/of/v1/payments", "idem-0001", obj().put("mandate_id", "m").put("amount_minor", 1).put("payee", "p").put("category", "c")));
        error(403, "insufficient_scope", a.post("/of/v1/services/stop_cheque", "idem-0002", obj().put("cheque_number", "000123")));
    }

    @Test void answersAreSignedByTheGateway() {
        Agent a = new Agent();
        a.obtain(new Customer(), READ, null, null);
        for (Response r : new Response[] {a.get("/of/v1/accounts/balances"), a.get("/of/v1/mandates")}) { // an answer and a refusal
            String path = r.statusCode() == 200 ? "/of/v1/accounts/balances" : "/of/v1/mandates";
            assertEquals(HttpSignatures.digest(r.asByteArray()), r.header("Content-Digest"));
            String base = "\"@status\": " + r.statusCode() + "\n\"content-digest\": " + r.header("Content-Digest") + "\n\"@method\";req: GET\n\"@target-uri\";req: " + ISS + path
                    + "\n\"@signature-params\": " + r.header("Signature-Input").substring(3);
            String sig = r.header("Signature");
            assertTrue(Jws.verify("ES256", Fakes.GATEWAY.pair().getPublic(), base.getBytes(StandardCharsets.UTF_8), Base64.getDecoder().decode(sig.substring(4, sig.length() - 1))));
        }
    }

    @Test void upgradeToWriteNeedsItsOwnApproval() {
        Customer c = new Customer();
        Agent a = new Agent();
        a.obtain(c, READ, null, null);
        error(400, "invalid_authorization_details", a.push(pay("user_consented"), "merge", a.grant));
        String oldAccess = a.access, oldRefresh = a.refresh, grant = a.grant;
        JsonNode asked = a.obtain(c, pay("user_consented"), "replace", a.grant);
        assertTrue(asked.path("statement").path("upgrade").asBoolean(), "the customer is told it is an upgrade");
        assertEquals(grant, a.grant);
        assertEquals(201, a.pay("idem-0001", 100, "grocer").statusCode());
        String access = a.access, refresh = a.refresh;
        a.access = oldAccess;
        error(401, "invalid_token", a.get("/of/v1/mandates")); // a token issued for reading never writes
        a.refresh = oldRefresh;
        error(400, "invalid_grant", a.renew());
        a.access = access;
        a.refresh = refresh;
        assertEquals(200, a.renew().statusCode());
    }

    @Test void onlyTheGrantsCustomerCanChangeIt() {
        Agent a = new Agent();
        a.obtain(new Customer(), READ, null, null);
        String uri = json(a.push(pay("autonomous"), "replace", a.grant)).path("request_uri").asText();
        Customer other = new Customer();
        assertEquals(404, other.in().body(obj().put("client_id", a.id).put("request_uri", uri).toString()).post("/of/v1/customer/approvals").statusCode());
        assertEquals(404, other.in().post("/of/v1/customer/grants/" + a.grant + "/revoke").statusCode());
        error(400, "invalid_grant_id", new Agent().push(READ, "merge", a.grant));
    }

    @Test void approvalIsBoundToTheRequestAndTheCustomersKey() {
        Customer c = new Customer();
        Agent a = new Agent();
        JsonNode one = c.open(a.id, json(a.push(READ, null, null)).path("request_uri").asText()), two = c.open(a.id, json(a.push(pay("autonomous"), null, null)).path("request_uri").asText());
        assertEquals(403, c.decide(two, c.yes(one)).statusCode(), "a yes to reading is no yes to paying");
        assertEquals(400, c.decide(two, obj().put("approve", true)).statusCode());
        assertEquals(200, c.decide(one, c.yes(one)).statusCode());
        assertEquals(409, c.decide(one, c.yes(one)).statusCode(), "answered once");
        Fakes.Key mine = c.key;
        c.key = Fakes.es256(null);
        assertEquals(403, c.decide(two, c.yes(two)).statusCode(), "another key cannot confirm for this customer");
        c.key = mine;
        Response no = c.decide(two, obj().put("approve", false));
        assertEquals("access_denied", query(json(no).path("redirect").asText()).get("error"));
        assertEquals(409, c.decide(two, c.yes(two)).statusCode());
    }

    @Test void proofsAreForOneRequestAndOneKey() {
        Agent a = new Agent();
        a.obtain(new Customer(), READ, null, null);
        String path = "/of/v1/accounts/balances", p = a.proof(a.dpop, "GET", path, a.access);
        assertEquals(200, given().header("Authorization", "DPoP " + a.access).header("DPoP", p).get(path).statusCode());
        error(401, "invalid_dpop_proof", given().header("Authorization", "DPoP " + a.access).header("DPoP", p).get(path)); // replay
        error(401, "invalid_token", given().header("Authorization", "DPoP " + a.access).header("DPoP", a.proof(Fakes.es256(null), "GET", path, a.access)).get(path)); // stolen token
        error(401, "invalid_dpop_proof", given().header("Authorization", "DPoP " + a.access).header("DPoP", a.proof(a.dpop, "POST", path, a.access)).get(path));
        error(401, "invalid_dpop_proof", given().header("Authorization", "DPoP " + a.access).header("DPoP", a.proof(a.dpop, "GET", "/of/v1/mandates", a.access)).get(path));
        error(401, "invalid_dpop_proof", given().header("Authorization", "DPoP " + a.access).header("DPoP", a.proof(a.dpop, "GET", path, null)).get(path));
        error(401, "invalid_token", given().header("Authorization", "Bearer " + a.access).get(path));
    }

    @Test void clientsAuthenticateToThisIssuerOnce() {
        Agent a = new Agent();
        String same = a.assertion(ISS);
        for (int status : new int[] {400, 401}) // the first is accepted and fails on the missing grant; the second is a replay
            assertEquals(status, given().contentType("application/x-www-form-urlencoded").header("DPoP", a.proof(a.dpop, "POST", "/of/oauth/token", null))
                    .formParam("client_assertion_type", "urn:ietf:params:oauth:client-assertion-type:jwt-bearer").formParam("client_assertion", same)
                    .formParam("grant_type", "refresh_token").formParam("refresh_token", "x").post("/of/oauth/token").statusCode());
        error(401, "invalid_client", given().contentType("application/x-www-form-urlencoded").header("DPoP", a.proof(a.dpop, "POST", "/of/oauth/token", null))
                .formParam("client_assertion_type", "urn:ietf:params:oauth:client-assertion-type:jwt-bearer").formParam("client_assertion", a.assertion("https://other.example"))
                .post("/of/oauth/token"));
    }

    @Test void malformedFormsAreTheClientsError() {
        for (String path : new String[] {"/of/oauth/par", "/of/oauth/token"}) {
            for (String body : new String[] {"grant_type=%ZZ", "grant_type=a&grant_type=b"})
                error(400, "invalid_request", given().contentType("application/x-www-form-urlencoded").body(body).post(path));
            for (String body : new String[] {"=&=", "=1%C2%8D&=&x", ""})   // the framework's own parser answered 500 to a pair without a name
                error(401, "invalid_client", given().contentType("application/x-www-form-urlencoded").body(body).post(path));
        }
    }

    @Test void codeUsedTwiceTakesBackItsTokens() {
        Agent a = new Agent();
        a.obtain(new Customer(), READ, null, null);
        assertEquals(200, a.get("/of/v1/accounts/balances").statusCode());
        error(400, "invalid_grant", a.redeem());
        error(401, "invalid_token", a.get("/of/v1/accounts/balances"));
    }

    @Test void requestsThatWriteMustBeSigned() {
        Agent a = new Agent();
        a.obtain(new Customer(), pay("user_consented"), null, null);
        String path = "/of/v1/payments";
        ObjectNode b = obj().put("mandate_id", a.mandate()).put("amount_minor", 100).put("payee", "grocer").put("category", "groceries");
        Map<String, String> h = a.signed(path, b.toString());
        b.put("amount_minor", 200); // changed after signing
        error(400, "invalid_request", given().headers(h).header("Idempotency-Key", "idem-0001").contentType("application/json").body(b.toString().getBytes(StandardCharsets.UTF_8)).post(path));
        h = a.signed(path, b.toString());
        h.remove("Signature");
        error(400, "invalid_request", given().headers(h).header("Idempotency-Key", "idem-0001").contentType("application/json").body(b.toString().getBytes(StandardCharsets.UTF_8)).post(path));
        h = a.signed(path, b.toString());
        h.put("Signature-Input", h.get("Signature-Input").replace(" \"content-digest\"", "")); // leaves the body out
        error(400, "invalid_request", given().headers(h).header("Idempotency-Key", "idem-0001").contentType("application/json").body(b.toString().getBytes(StandardCharsets.UTF_8)).post(path));
    }

    @Test void paymentsSettleHoldOrAreRefused() {
        Customer c = new Customer();
        Agent a = new Agent();
        a.obtain(c, pay("user_consented"), null, null);
        Response r = a.pay("idem-0001", 100, "grocer");
        assertEquals(201, r.statusCode(), r.asString());
        assertTrue(json(r).path("simulated").asBoolean());
        assertEquals(json(r).path("payment_id"), json(a.pay("idem-0001", 100, "grocer")).path("payment_id"), "the same key is the same payment");
        assertEquals(409, a.pay("idem-0001", 101, "grocer").statusCode());
        r = a.pay("idem-0002", 50001, "grocer");
        assertEquals(422, r.statusCode());
        assertEquals("per_payment", json(r).path("limit").asText());
        r = a.pay("idem-0003", 100, "stranger");
        assertEquals(202, r.statusCode(), r.asString());
        JsonNode h = c.holds();
        assertEquals(1, h.size());
        assertEquals("stranger", h.path(0).path("statement").path("payee").asText());
        assertEquals(404, new Customer().answer(h.path(0), obj().put("approve", false)).statusCode());
        assertEquals(400, c.answer(h.path(0), obj().put("approve", true)).statusCode(), "a yes needs the trusted surface");
        Response d = c.answer(h.path(0), c.yes(h.path(0)));
        assertEquals("SETTLED", json(d).path("state").asText(), d.asString());
        assertEquals("SETTLED", json(a.get("/of/v1/payments/" + json(r).path("payment_id").asText())).path("state").asText());
        assertEquals(0, c.holds().size());
        assertEquals(400, a.pay("idem-0004", 100, "x-123456789012").statusCode(), "no identity number as a payee");
    }

    @Test void authorisedModeHoldsEverything() {
        Customer c = new Customer();
        Agent a = new Agent();
        a.obtain(c, pay("authorised"), null, null);
        assertEquals(202, a.pay("idem-0001", 100, "grocer").statusCode());
        assertEquals("REFUSED", json(c.answer(c.holds().path(0), obj().put("approve", false))).path("state").asText());
    }

    @Test void servicesThatMatterWaitForTheCustomer() {
        Customer c = new Customer();
        Agent a = new Agent();
        a.obtain(c, "[{\"type\":\"service_initiation\",\"mode\":\"autonomous\",\"verbs\":[\"stop_cheque\",\"open_deposit\",\"update_contact\"]}]", null, null);
        assertEquals(201, a.post("/of/v1/services/stop_cheque", "idem-0001", obj().put("cheque_number", "000123")).statusCode());
        assertEquals(202, a.post("/of/v1/services/update_contact", "idem-0002", obj().put("email", "a@example.org")).statusCode());
        Response r = a.post("/of/v1/services/open_deposit", "idem-0003", obj().put("amount_minor", 100000).put("currency", "INR").put("tenure_months", 12));
        assertEquals(202, r.statusCode(), r.asString());
        error(403, "insufficient_scope", a.post("/of/v1/services/close_deposit", "idem-0004", obj().put("deposit_ref", "dep-1")));
        assertEquals(2, c.holds().size());
        for (JsonNode h : c.holds()) assertEquals("DONE", json(c.answer(h, c.yes(h))).path("state").asText());
        assertEquals("DONE", json(a.get("/of/v1/service-requests/" + json(r).path("service_id").asText())).path("state").asText());
        assertEquals(201, a.post("/of/v1/services/open_deposit", "idem-0003", obj().put("amount_minor", 100000).put("currency", "INR").put("tenure_months", 12)).statusCode());
    }

    @Test void theBankCarriesServiceRequestsOutAndIsAskedAgainWhenItIsAway() {
        Customer c = new Customer();
        Agent a = new Agent();
        a.obtain(c, "[{\"type\":\"service_initiation\",\"mode\":\"autonomous\",\"verbs\":[\"raise_dispute\",\"stop_cheque\",\"open_deposit\",\"close_deposit\"]}]", null, null);
        ObjectNode open = obj().put("amount_minor", 100000).put("currency", "INR").put("tenure_months", 12);
        String id = json(a.post("/of/v1/services/open_deposit", "idem-0001", open)).path("service_id").asText();
        assertFalse(Fakes.CARRIED.containsKey(id));                                     // nothing before the customer's yes
        JsonNode h = c.holds().path(0);
        JsonNode done = json(c.answer(h, c.yes(h)));
        assertEquals("dep-1", done.path("result").path("deposit_ref").asText());
        assertFalse(done.path("simulated").asBoolean());
        Fakes.Carried b = Fakes.CARRIED.get(id);
        assertEquals("open_deposit", b.verb());
        assertNotNull(b.confirmation());                                                // the bank keeps which yes it was

        String close = json(a.post("/of/v1/services/close_deposit", "idem-0002", obj().put("deposit_ref", "dep-9"))).path("service_id").asText();
        h = c.holds().path(0);
        assertEquals("REFUSED", json(c.answer(h, c.yes(h))).path("state").asText());
        assertEquals("no such deposit", json(a.get("/of/v1/service-requests/" + close)).path("reason").asText());

        Fakes.bankDown = true;
        ObjectNode dispute = obj().put("transaction_ref", "77").put("reason", "duplicate");
        try {
            Response r = a.post("/of/v1/services/raise_dispute", "idem-0003", dispute);
            assertEquals(202, r.statusCode(), r.asString());
            assertEquals("ACCEPTED", json(r).path("state").asText());
            assertEquals(202, a.post("/of/v1/services/raise_dispute", "idem-0003", dispute).statusCode());
        } finally {
            Fakes.bankDown = false;
        }
        actions.sendWaiting();
        Response again = a.post("/of/v1/services/raise_dispute", "idem-0003", dispute);
        assertEquals(201, again.statusCode(), again.asString());
        assertNull(Fakes.CARRIED.get(json(again).path("service_id").asText()).confirmation());
        assertTrue(json(a.post("/of/v1/services/stop_cheque", "idem-0004", obj().put("cheque_number", "000123"))).path("simulated").asBoolean());
    }

    @Test void revocationIsImmediateEvenWhenTheRailIsDown() {
        Customer c = new Customer();
        Agent a = new Agent();
        a.obtain(c, pay("user_consented"), null, null);
        String mandate = a.mandate();
        Fakes.railDown = true;
        assertEquals(200, c.in().post("/of/v1/customer/grants/" + a.grant + "/revoke").statusCode());
        error(401, "invalid_token", a.get("/of/v1/mandates"));
        error(400, "invalid_grant", a.renew());
        Fakes.railDown = false;
        assertEquals(A2AMandateRail.State.ACTIVE, rail.get(mandate).state());
        grants.endOnRail(); // the sweep
        assertEquals(A2AMandateRail.State.REVOKED, rail.get(mandate).state());
        JsonNode p = json(c.in().get("/of/v1/customer/permissions")).path("permissions").path(0);
        assertEquals("REVOKED", p.path("state").asText());
        assertEquals("revoke", json(c.in().get("/of/v1/customer/audit")).path("entries").path(0).path("action").asText());
    }

    @Test void approvalWithoutTheRailGrantsNothing() {
        Customer c = new Customer();
        Agent a = new Agent();
        JsonNode asked = c.open(a.id, json(a.push(pay("autonomous"), null, null)).path("request_uri").asText());
        Fakes.railDown = true;
        assertEquals(503, c.decide(asked, c.yes(asked)).statusCode());
        assertEquals(0, json(c.in().get("/of/v1/customer/permissions")).path("permissions").size());
        Fakes.railDown = false;
        Response again = c.decide(asked, c.yes(asked));
        assertEquals(200, again.statusCode(), "the customer can answer again");
        a.code = query(json(again).path("redirect").asText()).get("code");
        a.access = json(a.redeem()).path("access_token").asText();
        String mandate = a.mandate();
        grants.endOnRail(); // what the failed attempt left is not this grant's
        assertEquals(A2AMandateRail.State.ACTIVE, rail.get(mandate).state());
        assertEquals(1, rail.list(rail.get(mandate).terms().owner()).stream().filter(m -> m.state() == A2AMandateRail.State.ACTIVE).count());
    }

    @Test void agentEndsItsOwnGrant() {
        Agent a = new Agent(), b = new Agent();
        a.obtain(new Customer(), READ, null, null);
        b.obtain(new Customer(), READ, null, null);
        assertEquals(404, a.get("/of/v1/grants/" + b.grant).statusCode());
        String path = "/of/v1/grants/" + a.grant;
        assertEquals(200, given().header("Authorization", "DPoP " + a.access).header("DPoP", a.proof(a.dpop, "DELETE", path, a.access)).delete(path).statusCode());
        error(401, "invalid_token", a.get(path));
        assertEquals(200, b.get("/of/v1/grants/" + b.grant).statusCode());
    }

    @Test void requestsAreCheckedBeforeTheCustomerSeesThem() {
        Agent a = new Agent();
        error(400, "invalid_authorization_details", a.push("[{\"type\":\"account_read\",\"datatypes\":[\"balances\"]}," + pay("autonomous").substring(1), null, null));
        error(400, "invalid_authorization_details", a.push(pay("autonomous").replace("\"per_payment_minor\":50000", "\"per_payment_minor\":200000"), null, null));
        error(400, "invalid_request", a.push(READ, "replace", null));
        Response r = given().redirects().follow(false).queryParam("client_id", a.id).queryParam("request_uri", json(a.push(READ, null, null)).path("request_uri").asText()).get("/of/oauth/authorize");
        assertEquals(303, r.statusCode());
        assertTrue(r.header("Location").startsWith("https://bank.difme.local/permissions/approve?client_id="));
        assertEquals(ISS, json(given().get("/.well-known/oauth-authorization-server")).path("issuer").asText());
        assertFalse(json(given().get("/.well-known/jwks.json")).path("keys").path(0).has("d"));
        assertNotEquals(200, given().get("/of/v1/customer/permissions").statusCode());
    }

    // ---- assistants: no key, a bearer token for the commerce engine ----

    static final String ENGINE = "https://commerce.difme.local/mcp";

    static String assistant() {
        String id = "assistant-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        ObjectNode b = obj().put("name", "Chat assistant");
        b.putArray("redirect_uris").add(BACK);
        b.putObject("budget").put("per_payment_minor", 500000).put("per_month_minor", 1000000).put("days", 90).put("currency", "INR");
        given().contentType("application/json").body(b.toString()).put("/internal/assistants/" + id).then().statusCode(200);
        return id;
    }

    static Response authorize(String id, String back, String resource, String method, String verifier) {
        return given().redirects().follow(false).queryParam("client_id", id).queryParam("redirect_uri", back).queryParam("resource", resource).queryParam("response_type", "code")
                .queryParam("state", "s 1").queryParam("scope", "shop").queryParam("code_challenge", B64.sha256b64(verifier)).queryParam("code_challenge_method", method).get("/of/oauth/assistant/authorize");
    }

    static Response token(String id, String... more) {
        RequestSpecification f = given().contentType("application/x-www-form-urlencoded").formParam("client_id", id).formParam("resource", ENGINE);
        for (int i = 0; i < more.length; i += 2) f.formParam(more[i], more[i + 1]);
        return f.post("/of/oauth/assistant/token");
    }

    static Response inside(String path, ObjectNode b) { return given().contentType("application/json").body(b.toString()).post("/internal/assistant/" + path); }

    static JsonNode signIn(Customer c, String id) {
        String verifier = Ids.secret(32);
        Response r = authorize(id, BACK, ENGINE, "S256", verifier);
        assertEquals(303, r.statusCode(), r.asString());
        assertTrue(r.header("Location").startsWith("https://bank.difme.local/permissions/approve?"), r.header("Location"));
        JsonNode asked = c.open(id, query(r.header("Location")).get("request_uri"));
        assertEquals("Chat assistant", asked.path("statement").path("client_name").asText());
        assertEquals("authorised", asked.path("statement").path("authorization_details").path(0).path("mode").asText());
        Map<String, String> q = query(json(c.decide(asked, c.yes(asked))).path("redirect").asText());
        assertEquals(ISS + "/assistant", q.get("iss"));
        assertEquals("s 1", q.get("state"));
        error(400, "invalid_grant", token(id, "grant_type", "authorization_code", "code", q.get("code"), "redirect_uri", BACK, "code_verifier", Ids.secret(32)));
        Response t = token(id, "grant_type", "authorization_code", "code", q.get("code"), "redirect_uri", BACK, "code_verifier", verifier);
        assertEquals(200, t.statusCode(), t.asString());
        assertEquals("Bearer", json(t).path("token_type").asText());
        return json(t);
    }

    @Test void anAssistantAsksAndTheCustomerConfirmsEveryPayment() {
        Customer c = new Customer();
        String id = assistant();
        JsonNode t = signIn(c, id);
        ObjectNode tok = obj().put("token", t.path("access_token").asText());
        String session = json(inside("session", tok)).path("session").asText();
        assertTrue(session.matches("assistant:[A-Za-z0-9_-]{32}"), session);
        ObjectNode pay = tok.deepCopy().put("payee", "basket:abcdefgh").put("amount_minor", 4500).put("currency", "INR");
        Response held = inside("payments", pay);
        assertEquals(202, held.statusCode(), held.asString());
        assertEquals(json(held), json(inside("payments", pay)), "a basket is asked for once");
        assertEquals(409, inside("payments", pay.deepCopy().put("amount_minor", 4501)).statusCode());
        assertEquals(422, inside("payments", pay.deepCopy().put("payee", "basket:toolarge").put("amount_minor", 500001)).statusCode());
        assertEquals(422, inside("payments", pay.deepCopy().put("payee", "basket:dollars0").put("currency", "USD")).statusCode());
        error(400, "invalid_request", inside("payments", pay.deepCopy().put("payee", "grocer-01")));
        assertEquals(202, inside("payments", pay.deepCopy().put("payee", "bill:abcdefgh")).statusCode(), "a bill too");
        JsonNode found = json(given().get("/internal/assistant/payments/" + session + "/basket:abcdefgh"));
        assertEquals(json(held).path("payment_id"), found.path("payment_id"));
        assertEquals(404, given().get("/internal/assistant/payments/assistant:x/basket:abcdefgh").statusCode());
        JsonNode h = c.holds().path(0);
        assertEquals("SETTLED", json(c.answer(h, c.yes(h))).path("state").asText());

        // the same customer comes back to the same baskets; another one does not
        assertEquals(session, json(inside("session", obj().put("token", signIn(c, id).path("access_token").asText()))).path("session").asText());
        assertNotEquals(session, json(inside("session", obj().put("token", signIn(new Customer(), id).path("access_token").asText()))).path("session").asText());
        for (String g : json(c.in().get("/of/v1/customer/permissions")).findValuesAsText("grant_id")) grants.revoke(g, "customer");
        error(401, "invalid_token", inside("session", tok));
    }

    @Test void anAssistantsTokensOpenNothingElse() {
        Customer c = new Customer();
        String id = assistant();
        JsonNode t = signIn(c, id);
        Agent a = new Agent();
        a.access = t.path("access_token").asText();
        error(401, "invalid_token", a.get("/of/v1/mandates"));
        a.obtain(c, READ, null, null);
        error(401, "invalid_token", inside("session", obj().put("token", a.access)));
        error(401, "invalid_client", token(a.id, "grant_type", "refresh_token", "refresh_token", a.refresh));
        assertEquals(409, given().contentType("application/json").body("{\"name\":\"x\",\"redirect_uris\":[\"" + BACK + "\"],\"budget\":{\"per_payment_minor\":1,\"per_month_minor\":1,\"days\":1,\"currency\":\"INR\"}}")
                .put("/internal/assistants/" + a.id).statusCode(), "an agent does not become an assistant");
    }

    @Test void anAssistantOnTheCustomersComputerListensOnAnyPort() {
        String id = "desktop-" + java.util.UUID.randomUUID().toString().substring(0, 8), local = "http://127.0.0.1/callback";
        ObjectNode b = obj().put("name", "Desktop assistant");
        b.putObject("budget").put("per_payment_minor", 1).put("per_month_minor", 1).put("days", 1).put("currency", "INR");
        for (String bad : java.util.List.of("http://127.0.0.1:80/callback", "http://10.0.0.1/callback", "http://localhost.example/callback", "http://127.0.0.1", "http://localhost/a?b")) {
            b.putArray("redirect_uris").add(bad);
            error(400, "invalid_request", given().contentType("application/json").body(b.toString()).put("/internal/assistants/" + id));
        }
        b.putArray("redirect_uris").add(local).add("http://[::1]/");
        given().contentType("application/json").body(b.toString()).put("/internal/assistants/" + id).then().statusCode(200);
        for (String good : java.util.List.of(local, "http://127.0.0.1:49152/callback", "http://[::1]:8/")) {
            Response r = authorize(id, good, ENGINE, "S256", Ids.secret(32));
            assertEquals(303, r.statusCode(), good + r.asString());
        }
        for (String bad : java.util.List.of("http://127.0.0.1:/callback", "http://127.0.0.1:0/callback", "http://127.0.0.1:123456/callback", "http://127.0.0.1:80/other", "http://127.0.0.1:80/callback/",
                "http://127.0.0.1:80@evil.example/callback", "http://127.0.0.1:80/x/callback", "http://localhost:80/callback", "https://127.0.0.1:80/callback"))
            error(400, "invalid_request", authorize(id, bad, ENGINE, "S256", Ids.secret(32)));

        // the code is for the very address that was asked with
        Customer c = new Customer();
        String verifier = Ids.secret(32), mine = "http://127.0.0.1:49152/callback";
        JsonNode asked = c.open(id, query(authorize(id, mine, ENGINE, "S256", verifier).header("Location")).get("request_uri"));
        String to = json(c.decide(asked, c.yes(asked))).path("redirect").asText();
        assertTrue(to.startsWith(mine + "?"), to);
        error(400, "invalid_grant", token(id, "grant_type", "authorization_code", "code", query(to).get("code"), "redirect_uri", local, "code_verifier", verifier));
        assertEquals(200, token(id, "grant_type", "authorization_code", "code", query(to).get("code"), "redirect_uri", mine, "code_verifier", verifier).statusCode());
        // an agent with a key gets no such address
        b.remove("budget");
        assertEquals(400, given().contentType("application/json").body(b.toString()).put("/internal/clients/agent-" + id).statusCode());
    }

    @Test void anAssistantsRefreshTokenWorksOnce() {
        String id = assistant();
        JsonNode t = signIn(new Customer(), id);
        String first = t.path("refresh_token").asText();
        Response r = token(id, "grant_type", "refresh_token", "refresh_token", first);
        assertEquals(200, r.statusCode(), r.asString());
        assertNotEquals(first, json(r).path("refresh_token").asText());
        assertEquals(200, inside("session", obj().put("token", json(r).path("access_token").asText())).statusCode());
        error(400, "invalid_grant", token(id, "grant_type", "refresh_token", "refresh_token", first));
        error(401, "invalid_token", inside("session", obj().put("token", json(r).path("access_token").asText())));
        error(400, "invalid_grant", token(id, "grant_type", "refresh_token", "refresh_token", json(r).path("refresh_token").asText()));
    }

    @Test void anAssistantsErrorsGoOnlyToAnAddressItRegistered() {
        String id = assistant(), v = Ids.secret(32);
        error(400, "invalid_request", authorize(id, "https://evil.example/cb", ENGINE, "S256", v));
        error(401, "invalid_client", authorize("assistant-unknown", BACK, ENGINE, "S256", v));
        error(401, "invalid_client", authorize(new Agent().id, BACK, ENGINE, "S256", v));
        assertEquals("invalid_target", query(authorize(id, BACK, "https://elsewhere.example/mcp", "S256", v).header("Location")).get("error"));
        Map<String, String> q = query(authorize(id, BACK, ENGINE, "plain", v).header("Location"));
        assertEquals("invalid_request", q.get("error"));
        assertEquals("s 1", q.get("state"));
        JsonNode m = json(given().get("/.well-known/oauth-authorization-server/assistant"));
        assertEquals(ISS + "/assistant", m.path("issuer").asText());
        assertEquals("none", m.path("token_endpoint_auth_methods_supported").path(0).asText());
    }
}
