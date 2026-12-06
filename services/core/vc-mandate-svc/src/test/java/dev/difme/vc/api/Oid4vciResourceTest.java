package dev.difme.vc.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.startsWith;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.Test;

@QuarkusTest
class Oid4vciResourceTest {
    static final String PRE = "urn:ietf:params:oauth:grant-type:pre-authorized_code";
    static final String CLAIMS = "{\"account_ref\":\"XXXXXX4821\",\"ifsc\":\"DIFM0000001\",\"account_type\":\"savings\","
            + "\"holder_name\":\"Asha Rao\",\"opened_on\":\"2026-12-06\",\"kyc_path\":\"CAPPED_OTP_EKYC\"}";

    @Test
    void metadataAndNonce() {
        given().get("/.well-known/openid-credential-issuer").then().statusCode(200)
                .body("credential_issuer", equalTo("https://vc.difme.local"))
                .body("credential_configurations_supported.BankAccountVC.format", equalTo("dc+sd-jwt"));
        given().get("/.well-known/oauth-authorization-server").then().statusCode(200)
                .body("token_endpoint", equalTo("https://vc.difme.local/oid4vci/token"));
        given().post("/oid4vci/nonce").then().statusCode(200).header("Cache-Control", "no-store").body("c_nonce", org.hamcrest.Matchers.notNullValue());
    }

    @Test
    void offerTokenAndErrors() {
        JsonPath o = given().contentType("application/json").header("Idempotency-Key", "01938f2e-7c00-7000-8000-0000000000c1")
                .body("{\"credential_configuration_id\":\"BankAccountVC\",\"tx_code\":true,\"claims\":" + CLAIMS + "}")
                .post("/v1/issuer/offers").then().statusCode(201).body("offer_link", startsWith("openid-credential-offer://")).extract().jsonPath();
        String id = o.getString("offer_id"), tx = o.getString("tx_code");
        String code = given().get("/oid4vci/offers/" + id).then().statusCode(200).header("Cache-Control", "no-store")
                .extract().jsonPath().getString("grants.'" + PRE + "'.pre-authorized_code");
        given().contentType("application/x-www-form-urlencoded").formParam("grant_type", PRE).formParam("pre-authorized_code", code)
                .formParam("tx_code", tx).post("/oid4vci/token").then().statusCode(200).header("Cache-Control", "no-store")
                .body("token_type", equalTo("Bearer"));
        given().contentType("application/x-www-form-urlencoded").formParam("grant_type", PRE).formParam("pre-authorized_code", code)
                .formParam("tx_code", tx).post("/oid4vci/token").then().statusCode(400).body("error", equalTo("invalid_grant"));
        given().contentType("application/json").body("{}").post("/oid4vci/credential").then().statusCode(401)
                .header("WWW-Authenticate", startsWith("Bearer")).body("error", equalTo("invalid_token"));
        given().get("/oid4vci/offers/" + id).then().statusCode(404);
        given().contentType("application/json").header("Idempotency-Key", "01938f2e-7c00-7000-8000-0000000000c2")
                .body("{\"credential_configuration_id\":\"BankAccountVC\",\"claims\":{}}").post("/v1/issuer/offers").then().statusCode(422);
        given().contentType("application/json").header("Idempotency-Key", "01938f2e-7c00-7000-8000-0000000000c3")
                .body("{\"status\":\"revoked\"}").post("/v1/issuer/credentials/01938f2e-7c00-7000-8000-000000000009/status").then().statusCode(404);
    }
}
