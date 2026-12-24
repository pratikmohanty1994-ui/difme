package dev.difme.exchange.svc.task;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

import dev.difme.exchange.svc.Exchange;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** The TaskSpec market over HTTP: open, sealed bid as the provider's workload, award, fund, submit; receipts only from the verifier. */
@QuarkusTest
@io.quarkus.test.junit.TestProfile(TaskResourceTest.ShortWindow.class)
class TaskResourceTest {
    public static class ShortWindow implements io.quarkus.test.junit.QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("difme.tasks.bid-window-ms", "3000", "difme.tasks.expiry-tick-ms", "0");
        }
    }

    static final AtomicInteger N = new AtomicInteger(100);
    static final String PROVIDER = "spiffe://difme.local/ns/partners/sa/provider-one";

    @Inject Exchange exchange;

    static String key() { return TaskMarketTest.uuid7(N.incrementAndGet()); }

    static String xfcc(String spiffe) { return "By=spiffe://difme.local/ns/exchange/sa/exchange-svc;Hash=00;URI=" + spiffe; }

    /** A delegating buyer submits a TaskSpec its principal's device key (P-256, kid = thumbprint) signed. */
    @Test
    void aPrincipalsOwnKeySigns() throws Exception {
        TaskMarketTest fx = new TaskMarketTest();
        fx.now.set(System.currentTimeMillis());
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
        KeyPair device = g.generateKeyPair(), other = g.generateKeyPair();
        Map<String, String> jwk = jwk((java.security.interfaces.ECPublicKey) device.getPublic());
        String principal = "cust-" + N.incrementAndGet();
        // only a delegating buyer, as its own workload, and never a private key
        given().contentType(ContentType.JSON).header("Idempotency-Key", key()).header("X-Forwarded-Client-Cert", xfcc(PROVIDER))
                .body(Map.of("principal", principal, "jwk", jwk)).post("/v1/tasks/principals").then().statusCode(403);
        Map<String, String> priv = new java.util.HashMap<>(jwk);
        priv.put("d", jwk.get("x"));
        given().contentType(ContentType.JSON).header("Idempotency-Key", key()).header("X-Forwarded-Client-Cert", xfcc(TaskMarketTest.BUYER))
                .body(Map.of("principal", principal, "jwk", priv)).post("/v1/tasks/principals").then().statusCode(400);
        Map<String, String> offCurve = new java.util.HashMap<>(jwk);
        offCurve.put("y", jwk.get("x"));
        given().contentType(ContentType.JSON).header("Idempotency-Key", key()).header("X-Forwarded-Client-Cert", xfcc(TaskMarketTest.BUYER))
                .body(Map.of("principal", principal, "jwk", offCurve)).post("/v1/tasks/principals").then().statusCode(400);
        String kid = given().contentType(ContentType.JSON).header("Idempotency-Key", key()).header("X-Forwarded-Client-Cert", xfcc(TaskMarketTest.BUYER))
                .body(Map.of("principal", principal, "jwk", jwk)).post("/v1/tasks/principals").then().statusCode(201)
                .extract().jsonPath().getString("kid");
        given().contentType(ContentType.JSON).header("Idempotency-Key", key()).header("X-Forwarded-Client-Cert", xfcc(TaskMarketTest.BUYER))
                .body(Map.of("principal", "someone-else", "jwk", jwk)).post("/v1/tasks/principals").then().statusCode(409);

        var spec = fx.spec(400 + N.incrementAndGet(), null);
        // signed by another key under the principal's kid: refused
        given().contentType(ContentType.JSON).header("Idempotency-Key", key()).body(Map.of("jws", es256(spec, kid, other)))
                .post("/v1/tasks").then().statusCode(422);
        String id = given().contentType(ContentType.JSON).header("Idempotency-Key", key()).body(Map.of("jws", es256(spec, kid, device)))
                .post("/v1/tasks").then().statusCode(201).extract().jsonPath().getString("task_id");
        given().header("X-Forwarded-Client-Cert", xfcc(PROVIDER)).get("/v1/tasks/" + id + "/principal").then().statusCode(403);
        given().header("X-Forwarded-Client-Cert", xfcc(TaskMarketTest.BUYER)).get("/v1/tasks/" + id + "/principal").then().statusCode(200)
                .body("principal", equalTo(principal)).body("open_mandate_id", org.hamcrest.Matchers.matchesPattern(TaskMarket.UUID7));
    }

    static Map<String, String> jwk(java.security.interfaces.ECPublicKey k) {
        java.util.Base64.Encoder b = java.util.Base64.getUrlEncoder().withoutPadding();
        return Map.of("kty", "EC", "crv", "P-256", "x", b.encodeToString(fixed(k.getW().getAffineX())), "y", b.encodeToString(fixed(k.getW().getAffineY())));
    }

    static byte[] fixed(java.math.BigInteger v) {
        byte[] raw = v.toByteArray(), out = new byte[32];
        int n = Math.min(raw.length, 32);
        System.arraycopy(raw, raw.length - n, out, 32 - n, n);
        return out;
    }

    /** ES256 compact JWS with a kid; the DER signature turned into JOSE r||s. */
    static String es256(Map<String, Object> payload, String kid, KeyPair k) throws Exception {
        java.util.Base64.Encoder b = java.util.Base64.getUrlEncoder().withoutPadding();
        String h = b.encodeToString(("{\"alg\":\"ES256\",\"typ\":\"taskspec+jwt\",\"kid\":\"" + kid + "\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String p = b.encodeToString(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsBytes(payload));
        java.security.Signature s = java.security.Signature.getInstance("SHA256withECDSAinP1363Format");
        s.initSign(k.getPrivate());
        s.update((h + "." + p).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        return h + "." + p + "." + b.encodeToString(s.sign());
    }

    @Test
    void aTaskOverHttp() throws Exception {
        TaskMarketTest fx = new TaskMarketTest();
        KeyPair buyer = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        exchange.registerPartyKey(TaskMarketTest.BUYER, buyer.getPublic());
        fx.now.set(System.currentTimeMillis());
        var spec = fx.spec(200 + N.incrementAndGet(), null);
        String jws = TaskMarketTest.sign(spec, buyer.getPrivate());
        String k = key();
        String id = given().contentType(ContentType.JSON).header("Idempotency-Key", k).body(Map.of("jws", jws)).post("/v1/tasks")
                .then().statusCode(201).body("state", equalTo("OPEN")).extract().jsonPath().getString("task_id");
        long opened = System.currentTimeMillis();
        given().contentType(ContentType.JSON).header("Idempotency-Key", k).body(Map.of("jws", jws)).post("/v1/tasks").then().statusCode(201);
        given().contentType(ContentType.JSON).header("Idempotency-Key", k).body(Map.of("jws", jws + "x")).post("/v1/tasks").then().statusCode(409);
        given().contentType(ContentType.JSON).body(Map.of("jws", jws)).post("/v1/tasks").then().statusCode(400);
        String digest = given().get("/v1/tasks/" + id).then().statusCode(200).extract().jsonPath().getString("spec_digest");

        String c = TaskMarket.commitment(50_000, TaskMarketTest.BOND, "salt-http-0123456789");
        given().contentType(ContentType.JSON).header("Idempotency-Key", key()).body(Map.of("provider", PROVIDER, "commitment", c))
                .post("/v1/tasks/" + id + "/bids").then().statusCode(403);   // no workload identity
        given().contentType(ContentType.JSON).header("Idempotency-Key", key()).header("X-Forwarded-Client-Cert", xfcc("spiffe://difme.local/ns/partners/sa/someone-else"))
                .body(Map.of("provider", PROVIDER, "commitment", c)).post("/v1/tasks/" + id + "/bids").then().statusCode(403);
        // identity registry: no card, no bid; a card is registered only as one's own workload, and must take on the tier
        given().contentType(ContentType.JSON).header("Idempotency-Key", key()).header("X-Forwarded-Client-Cert", xfcc(PROVIDER))
                .body(Map.of("provider", PROVIDER, "commitment", c)).post("/v1/tasks/" + id + "/bids").then().statusCode(403)
                .body("title", containsString("agent card"));
        Map<String, Object> card = Map.of("spiffe_id", PROVIDER, "platform", "did:web:partners.difme.local",
                "a2a_endpoint", "https://provider-one.partners.difme.local/a2a", "tiers", java.util.List.of(3));
        given().contentType(ContentType.JSON).body(card).put("/v1/registry/agents/provider-one").then().statusCode(403);
        given().contentType(ContentType.JSON).header("X-Forwarded-Client-Cert", xfcc("spiffe://difme.local/ns/partners/sa/someone-else"))
                .body(card).put("/v1/registry/agents/provider-one").then().statusCode(403);
        given().contentType(ContentType.JSON).header("X-Forwarded-Client-Cert", xfcc(PROVIDER)).body(card)
                .put("/v1/registry/agents/provider-one").then().statusCode(200).body("agent_id", equalTo("provider-one"));
        given().contentType(ContentType.JSON).header("Idempotency-Key", key()).header("X-Forwarded-Client-Cert", xfcc(PROVIDER))
                .body(Map.of("provider", PROVIDER, "commitment", c)).post("/v1/tasks/" + id + "/bids").then().statusCode(422)
                .body("title", containsString("tier 2"));
        Map<String, Object> card2 = new java.util.HashMap<>(card);
        card2.put("tiers", java.util.List.of(2, 3));
        given().contentType(ContentType.JSON).header("X-Forwarded-Client-Cert", xfcc(PROVIDER)).body(card2)
                .put("/v1/registry/agents/provider-one").then().statusCode(200);
        given().get("/v1/registry/agents/provider-one").then().statusCode(200).body("spiffe_id", equalTo(PROVIDER));
        given().get("/v1/registry/agents?tier=2").then().statusCode(200).body("agent_id", org.hamcrest.Matchers.hasItem("provider-one"));
        given().get("/v1/registry/agents/provider-one/reputation").then().statusCode(200).body("score", equalTo(8000)).body("jobs", equalTo(0));
        given().get("/v1/registry/agents/nobody").then().statusCode(404);
        given().contentType(ContentType.JSON).header("Idempotency-Key", key()).header("X-Forwarded-Client-Cert", xfcc(PROVIDER))
                .body(Map.of("provider", PROVIDER, "commitment", c)).post("/v1/tasks/" + id + "/bids").then().statusCode(202);
        Thread.sleep(Math.max(0, opened + 3100 - System.currentTimeMillis()));
        given().contentType(ContentType.JSON).header("Idempotency-Key", key()).header("X-Forwarded-Client-Cert", xfcc(PROVIDER))
                .body(Map.of("provider", PROVIDER, "fee_minor", 50_000, "bond_minor", TaskMarketTest.BOND, "salt", "salt-http-0123456789"))
                .post("/v1/tasks/" + id + "/bids/reveal").then().statusCode(200);
        // only the buyer ends the reveals and commits its money
        given().header("Idempotency-Key", key()).post("/v1/tasks/" + id + "/award").then().statusCode(403);
        given().header("Idempotency-Key", key()).header("X-Forwarded-Client-Cert", xfcc(PROVIDER)).post("/v1/tasks/" + id + "/award").then().statusCode(403);
        given().header("Idempotency-Key", key()).header("X-Forwarded-Client-Cert", xfcc(TaskMarketTest.BUYER)).post("/v1/tasks/" + id + "/award")
                .then().statusCode(200).body("provider", equalTo(PROVIDER)).body("fee_minor", equalTo(50_000));
        given().contentType(ContentType.JSON).header("Idempotency-Key", key()).header("X-Forwarded-Client-Cert", xfcc(PROVIDER))
                .body(Map.of("expected_max_fee_minor", TaskMarketTest.FEE, "expected_spec_digest", digest, "provider", PROVIDER))
                .post("/v1/tasks/" + id + "/fund").then().statusCode(403);
        given().contentType(ContentType.JSON).header("Idempotency-Key", key()).header("X-Forwarded-Client-Cert", xfcc(TaskMarketTest.BUYER))
                .body(Map.of("expected_max_fee_minor", TaskMarketTest.FEE - 1, "expected_spec_digest", digest, "provider", PROVIDER))
                .post("/v1/tasks/" + id + "/fund").then().statusCode(409).body("title", containsString("drifted"));
        given().contentType(ContentType.JSON).header("Idempotency-Key", key()).header("X-Forwarded-Client-Cert", xfcc(TaskMarketTest.BUYER))
                .body(Map.of("expected_max_fee_minor", TaskMarketTest.FEE, "expected_spec_digest", digest, "provider", PROVIDER))
                .post("/v1/tasks/" + id + "/fund").then().statusCode(200).body("state", equalTo("FUNDED"));
        given().contentType(ContentType.JSON).header("Idempotency-Key", key()).header("X-Forwarded-Client-Cert", xfcc(PROVIDER))
                .body(Map.of("artifact_digest", TaskMarketTest.ARTIFACT, "artifact_uri", "oci://registry.difme.local/a", "nonce", "nonce-http-0123456789"))
                .post("/v1/tasks/" + id + "/submissions").then().statusCode(202).body("state", equalTo("SUBMITTED"));
        // receipts: only the verifier's workload, and (until the verifier is wired) none is affirming
        given().contentType(ContentType.JSON).header("Idempotency-Key", key()).header("X-Forwarded-Client-Cert", xfcc(PROVIDER))
                .body(Map.of("receipt_jws", "a.b.c", "eat", "x")).post("/v1/tasks/" + id + "/receipts").then().statusCode(403);
        given().contentType(ContentType.JSON).header("Idempotency-Key", key()).header("X-Forwarded-Client-Cert", xfcc("spiffe://difme.local/ns/verifier/sa/verifier"))
                .body(Map.of("receipt_jws", "a.b.c", "eat", "x")).post("/v1/tasks/" + id + "/receipts").then().statusCode(403)
                .body("title", containsString("no verifier"));
        // validation registry: the verifier's refused receipt is logged (the provider's never reached the market)
        given().get("/v1/tasks/" + id + "/validations").then().statusCode(200).body("size()", equalTo(1))
                .body("[0].outcome", equalTo("refused")).body("[0].receipt_sha256", equalTo(TaskMarket.b64(TaskMarket.sha256("a.b.c"))));
        // reviews: only after settlement or a slash, only by the buyer
        given().contentType(ContentType.JSON).header("Idempotency-Key", key()).header("X-Forwarded-Client-Cert", xfcc(TaskMarketTest.BUYER))
                .body(Map.of("score", 90)).post("/v1/tasks/" + id + "/feedback").then().statusCode(409);
        given().contentType(ContentType.JSON).header("Idempotency-Key", key()).header("X-Forwarded-Client-Cert", xfcc(PROVIDER))
                .body(Map.of("score", 100)).post("/v1/tasks/" + id + "/feedback").then().statusCode(409);
        given().header("Idempotency-Key", key()).post("/v1/tasks/" + id + "/refund").then().statusCode(409).body("title", containsString("expires at"));
        given().get("/v1/tasks/kernels").then().statusCode(503).body("title", containsString("no verifier"));
        given().get("/v1/tasks/" + TaskMarketTest.uuid7(999_999)).then().statusCode(404);
    }
}
