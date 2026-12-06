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
}
