package dev.difme.vc.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

@QuarkusTest
class MandateResourceTest {
    static final String ID = "01938f2e-7c00-7000-8000-000000000001";

    @Test
    void idempotencyKeyIsRequiredAndBoundToTheBody() {
        given().contentType("application/json").body("{\"jws\":\"a.b.c\"}").post("/v1/mandates/" + ID + "/closed")
                .then().statusCode(400).contentType("application/problem+json");
        String key = "01938f2e-7c00-7000-8000-0000000000aa";
        // unknown mandate: 404, kept for the key
        given().contentType("application/json").header("Idempotency-Key", key).body("{\"jws\":\"a.b.c\"}")
                .post("/v1/mandates/" + ID + "/closed").then().statusCode(404);
        given().contentType("application/json").header("Idempotency-Key", key).body("{\"jws\":\"a.b.c\"}")
                .post("/v1/mandates/" + ID + "/closed").then().statusCode(404);
        given().contentType("application/json").header("Idempotency-Key", key).body("{\"jws\":\"x.y.z\"}")
                .post("/v1/mandates/" + ID + "/closed").then().statusCode(409);
    }

    @Test
    void malformedRequests() {
        given().get("/v1/mandates/not-an-id").then().statusCode(404);
        given().get("/v1/mandates/" + ID).then().statusCode(404).body("status", equalTo(404));
        given().contentType("application/json").header("Idempotency-Key", "01938f2e-7c00-7000-8000-0000000000ab").body("[]")
                .post("/v1/mandates/open").then().statusCode(400);
        given().contentType("application/json").header("Idempotency-Key", "01938f2e-7c00-7000-8000-0000000000ac")
                .body("{\"jws\":\"bm90.anNvbg.c2ln\",\"surface_event\":{\"event_jws\":\"a\",\"device_eat\":\"b\"}}")
                .post("/v1/mandates/open").then().statusCode(422);
        given().get("/status/2").then().statusCode(404);
    }

    @Test
    void eSignIsHumanOnly() {
        String human = "{\"event_jws\":\"a.b.c\",\"device_eat\":\"ZWF0\"}";
        given().contentType("application/json").body(human).post("/v1/mandates/" + ID + "/esign").then().statusCode(400);
        // an agent workload is refused before anything else is looked at
        given().contentType("application/json").header("Idempotency-Key", "01938f2e-7c00-7000-8000-0000000000b1")
                .header("X-Forwarded-Client-Cert", "By=spiffe://difme.local/ns/vc/sa/vc-mandate-svc;Hash=00;URI=spiffe://difme.local/ns/partner-agent/sa/partner-agent")
                .body(human).post("/v1/mandates/" + ID + "/esign").then().statusCode(403).body("title", org.hamcrest.Matchers.containsString("NoAutonomousESign"));
        given().contentType("application/json").header("Idempotency-Key", "01938f2e-7c00-7000-8000-0000000000b2")
                .body(human).post("/v1/mandates/" + ID + "/esign").then().statusCode(404);
        given().get("/v1/mandates/" + ID + "/esign/" + ID).then().statusCode(404);
        given().get("/v1/mandates/" + ID + "/document").then().statusCode(404);
        given().contentType("application/xml").body("<not-xml").post("/v1/esign/response").then().statusCode(400);
    }

    @Test
    void xfccIdentities() {
        org.junit.jupiter.api.Assertions.assertEquals(java.util.List.of("spiffe://a/ns/x/sa/y", "spiffe://a/ns/z/sa/w"),
                MandateResource.callers("By=spiffe://a/ns/vc/sa/v;Hash=1;URI=spiffe://a/ns/x/sa/y,By=b;URI=\"spiffe://a/ns/z/sa/w\""));
        org.junit.jupiter.api.Assertions.assertEquals(java.util.List.of(), MandateResource.callers(null));
    }
}
