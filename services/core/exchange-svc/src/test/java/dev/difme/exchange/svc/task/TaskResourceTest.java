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
            return Map.of("difme.tasks.bid-window-ms", "800", "difme.tasks.expiry-tick-ms", "0");
        }
    }

    static final AtomicInteger N = new AtomicInteger(100);
    static final String PROVIDER = "spiffe://difme.local/ns/partners/sa/provider-one";

    @Inject Exchange exchange;

    static String key() { return TaskMarketTest.uuid7(N.incrementAndGet()); }

    static String xfcc(String spiffe) { return "By=spiffe://difme.local/ns/exchange/sa/exchange-svc;Hash=00;URI=" + spiffe; }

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
        given().contentType(ContentType.JSON).header("Idempotency-Key", k).body(Map.of("jws", jws)).post("/v1/tasks").then().statusCode(201);
        given().contentType(ContentType.JSON).header("Idempotency-Key", k).body(Map.of("jws", jws + "x")).post("/v1/tasks").then().statusCode(409);
        given().contentType(ContentType.JSON).body(Map.of("jws", jws)).post("/v1/tasks").then().statusCode(400);
        String digest = given().get("/v1/tasks/" + id).then().statusCode(200).extract().jsonPath().getString("spec_digest");

        String c = TaskMarket.commitment(50_000, TaskMarketTest.BOND, "salt-http-0123456789");
        given().contentType(ContentType.JSON).header("Idempotency-Key", key()).body(Map.of("provider", PROVIDER, "commitment", c))
                .post("/v1/tasks/" + id + "/bids").then().statusCode(403);   // no workload identity
        given().contentType(ContentType.JSON).header("Idempotency-Key", key()).header("X-Forwarded-Client-Cert", xfcc("spiffe://difme.local/ns/partners/sa/someone-else"))
                .body(Map.of("provider", PROVIDER, "commitment", c)).post("/v1/tasks/" + id + "/bids").then().statusCode(403);
        given().contentType(ContentType.JSON).header("Idempotency-Key", key()).header("X-Forwarded-Client-Cert", xfcc(PROVIDER))
                .body(Map.of("provider", PROVIDER, "commitment", c)).post("/v1/tasks/" + id + "/bids").then().statusCode(202);
        Thread.sleep(900);
        given().contentType(ContentType.JSON).header("Idempotency-Key", key()).header("X-Forwarded-Client-Cert", xfcc(PROVIDER))
                .body(Map.of("provider", PROVIDER, "fee_minor", 50_000, "bond_minor", TaskMarketTest.BOND, "salt", "salt-http-0123456789"))
                .post("/v1/tasks/" + id + "/bids/reveal").then().statusCode(200);
        given().header("Idempotency-Key", key()).post("/v1/tasks/" + id + "/award").then().statusCode(200);
        given().contentType(ContentType.JSON).header("Idempotency-Key", key())
                .body(Map.of("expected_max_fee_minor", TaskMarketTest.FEE - 1, "expected_spec_digest", digest, "provider", PROVIDER))
                .post("/v1/tasks/" + id + "/fund").then().statusCode(409).body("title", containsString("drifted"));
        given().contentType(ContentType.JSON).header("Idempotency-Key", key())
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
        given().header("Idempotency-Key", key()).post("/v1/tasks/" + id + "/refund").then().statusCode(409).body("title", containsString("expires at"));
        given().get("/v1/tasks/" + TaskMarketTest.uuid7(999_999)).then().statusCode(404);
    }
}
