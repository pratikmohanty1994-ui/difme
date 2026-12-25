package dev.difme.exchange.svc.fulfil;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** FR-07 over HTTP: request -> quotes -> award -> execute -> the simulated attestation service and provider sign the proof. */
@QuarkusTest
@io.quarkus.test.junit.TestProfile(ServiceExchangeResourceTest.LongWindow.class)
class ServiceExchangeResourceTest {
    /** The packs' 500 ms quote window can be shorter than two HTTP round trips on a busy test JVM. */
    public static class LongWindow implements io.quarkus.test.junit.QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("difme.exchange.window-override-ms", "1500");
        }
    }

    static final String H = "a".repeat(64), R = "b".repeat(64), M = "c".repeat(96);

    @Test
    void runItForMeOverHttp() throws Exception {
        given().get("/v1/exchange/services").then().statusCode(200).body("packs", hasItem("fr09-check"));
        long id = given().contentType(ContentType.JSON).body(Map.of("requester", "requester-9", "budgetMinor", 50_000, "currency", "INR",
                        "spec", Map.of("jobSha256", H, "measurements", List.of(M)), "facts", Map.of("measurementsGiven", true, "jobHashGiven", true)))
                .post("/v1/exchange/services/fr07-run/requests").then().statusCode(201).body("state", equalTo("OPEN"))
                .extract().jsonPath().getLong("id");
        given().contentType(ContentType.JSON).body(Map.of("providerId", 71, "priceMinor", 40_000, "latencyMicros", 2_000))
                .post("/v1/exchange/services/requests/" + id + "/quotes").then().statusCode(202);
        given().contentType(ContentType.JSON).body(Map.of("providerId", 72, "priceMinor", 45_000, "latencyMicros", 2_000))
                .post("/v1/exchange/services/requests/" + id + "/quotes").then().statusCode(202);
        long closes = given().get("/v1/exchange/services/requests/" + id).then().extract().jsonPath().getLong("closesAtMs");
        Thread.sleep(Math.max(0, closes - System.currentTimeMillis() + 5));
        given().post("/v1/exchange/services/requests/" + id + "/award").then().statusCode(200).body("state", equalTo("AWARDED"))
                .body("ranking[0].providerId", equalTo(71));
        given().post("/v1/exchange/services/requests/" + id + "/execute").then().statusCode(200).body("state", equalTo("EXECUTED"))
                .body("escrow.heldMinor", equalTo(50_000));
        // a proof missing the TEE quote is refused
        given().contentType(ContentType.JSON).body(List.of(Map.of("type", "RESULT", "issuer", "provider:71", "claims", Map.of("resultSha256", R, "jobSha256", H))))
                .post("/v1/exchange/services/requests/" + id + "/sim/attestations").then().statusCode(422);
        given().contentType(ContentType.JSON).body(List.of(
                        Map.of("type", "TEE_QUOTE", "issuer", "attestation:trustee", "claims", Map.of("tee", "TDX", "measurement", M, "reportData", R)),
                        Map.of("type", "RESULT", "issuer", "provider:71", "claims", Map.of("resultSha256", R, "jobSha256", H))))
                .post("/v1/exchange/services/requests/" + id + "/sim/attestations").then().statusCode(200).body("state", equalTo("FULFILLED"))
                .body("escrow.releasedMinor", equalTo(40_000)).body("escrow.refundedMinor", equalTo(10_000));
        given().get("/v1/exchange/services/fr07-run/providers/71").then().statusCode(200);
        given().contentType(ContentType.JSON).body(Map.of("requester", "r", "budgetMinor", 1_000, "currency", "INR",
                        "spec", Map.of("jobSha256", H, "measurements", List.of(M)), "facts", Map.of("measurementsGiven", false, "jobHashGiven", true)))
                .post("/v1/exchange/services/fr07-run/requests").then().statusCode(422).body("findings.code", hasItem("NO_MEASUREMENTS"));
        given().contentType(ContentType.JSON).body(Map.of("requester", "r", "budgetMinor", 1_000, "currency", "INR", "spec", Map.of()))
                .post("/v1/exchange/services/fr99-none/requests").then().statusCode(404);
        given().contentType(ContentType.JSON).body(Map.of("name", "depository:nsdl", "publicKey", "notakey"))
                .post("/v1/exchange/parties").then().statusCode(400);
    }
}
