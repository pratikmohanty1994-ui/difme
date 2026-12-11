package dev.difme.vc.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

@QuarkusTest
class SurfaceResourceTest {
    @Test
    void relaysTheVerifiersChallengeForADevice() {
        given().contentType("application/json").body("{\"device_id\":\"ci-device-1\"}").post("/v1/surface/challenges")
                .then().statusCode(200).body("device_id", equalTo("ci-device-1")).body("nonce", equalTo("bm9uY2UtZm9yLWNpLWRldmljZS0x"));
        given().contentType("application/json").body("{}").post("/v1/surface/challenges").then().statusCode(400);
        given().contentType("application/json").body("{\"device_id\":\"a b\"}").post("/v1/surface/challenges").then().statusCode(400);
    }
}
