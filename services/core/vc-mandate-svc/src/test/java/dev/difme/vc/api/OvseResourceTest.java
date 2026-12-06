package dev.difme.vc.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

@QuarkusTest
class OvseResourceTest {
    @Test
    void presentationRequestsAreChecked() {
        given().contentType("application/json").body("{}").post("/v1/ovse/presentations").then().statusCode(400);
        given().contentType("application/json").header("Idempotency-Key", "01938f2e-7c00-7000-8000-0000000000c1")
                .body("{\"format\":\"dc+sd-jwt\",\"presentation\":\"a.b.c~\",\"purpose\":\"marketing\",\"nonce\":\"nonce-0000000001\"}")
                .post("/v1/ovse/presentations").then().statusCode(400).body("title", containsString("purpose"));
        given().contentType("application/json").header("Idempotency-Key", "01938f2e-7c00-7000-8000-0000000000c2")
                .body("{\"format\":\"dc+sd-jwt\",\"presentation\":\"bm90.anNvbg.c2ln~\",\"purpose\":\"age_check\",\"nonce\":\"nonce-0000000002\"}")
                .post("/v1/ovse/presentations").then().statusCode(422);
        given().header("Idempotency-Key", "01938f2e-7c00-7000-8000-0000000000c3").delete("/v1/ovse/consents/01938f2e-7c00-7000-8000-000000000009")
                .then().statusCode(404);
        given().header("Idempotency-Key", "01938f2e-7c00-7000-8000-0000000000c4").delete("/v1/ovse/consents/nope").then().statusCode(404);
    }

    @Test
    void sandboxIsOffUnlessEnabled() {
        given().get("/uidai-sandbox/.well-known/jwks.json").then().statusCode(404).body("title", containsString("simulated"));
        given().get("/uidai-sandbox/credentials/status/x").then().statusCode(404);
    }

    @Test
    void replayedVerificationKeepsNoClaims() {
        org.junit.jupiter.api.Assertions.assertEquals("{\"verified\":true,\"claims\":{},\"consent_receipt_id\":\"r\",\"replayed\":true}",
                OvseResource.withoutClaims("{\"verified\":true,\"claims\":{\"ResidentName\":\"x\"},\"consent_receipt_id\":\"r\"}"));
    }
}
