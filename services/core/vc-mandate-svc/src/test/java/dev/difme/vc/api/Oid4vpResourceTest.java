package dev.difme.vc.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

/** The signed-request endpoints over HTTP; here the security module is unreachable, so nothing is signed or published. */
@QuarkusTest
class Oid4vpResourceTest {
    static final String ID = "0190a5e4-0000-7000-8000-000000000001";

    @Test
    void anUnknownRequestIsTheWalletsError() {
        for (String id : new String[] {ID, "x"})
            given().accept("application/json, application/oauth-authz-req+jwt").get("/oid4vp/request/" + id)
                    .then().statusCode(404).contentType("application/json").body("error", equalTo("invalid_request"));
    }

    @Test
    void withoutTheSecurityModuleThereIsNoRequestAndNoDidDocument() {
        given().get("/.well-known/did.json").then().statusCode(503);
        given().contentType("application/json").header("Idempotency-Key", ID).body("{\"purpose\":\"age_check\"}")
                .post("/v1/oid4vp/requests").then().statusCode(503);
    }
}
