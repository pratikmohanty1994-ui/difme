package dev.difme.vc.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.TestKeys;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import dev.difme.vc.mandate.Mandates;
import dev.difme.vc.surface.SurfaceEvents;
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

    private static String body(TestKeys.Key signer, TestKeys.Key named, String action, String subject, String digest, String askedDigest) {
        byte[] eat = "eat".getBytes();
        ObjectNode e = Jwk.JSON.createObjectNode().put("jti", B64.enc(java.util.UUID.randomUUID().toString())).put("action", action)
                .put("mandate_id", subject).put("digest", digest).put("iat", System.currentTimeMillis() / 1000).put("device_id", "dev-1")
                .put("eat_nonce", B64.enc("nonce")).put("eat_digest", B64.enc(B64.sha256(eat))).put("binary_sha256", "ab");
        ObjectNode b = Jwk.JSON.createObjectNode().put("action", action).put("subject_id", subject).put("digest", askedDigest);
        b.set("holder_jwk", named.jwk());
        b.putObject("surface_event").put("event_jws", Jws.sign(Jwk.JSON.createObjectNode().put("typ", SurfaceEvents.TYP), e, signer.signer()))
                .put("device_eat", B64.enc(eat));
        return b.toString();
    }

    private static io.restassured.response.ValidatableResponse confirm(String body) {
        return given().contentType("application/json").header("Idempotency-Key", Mandates.uuid7()).body(body).post("/v1/surface/confirmations").then();
    }

    @Test
    void confirmsOneHumanActForAnotherServiceOnce() {
        TestKeys.Key human = TestKeys.es256(), other = TestKeys.es256();
        String subject = Mandates.uuid7(), seen = B64.sha256b64("seen"), else_ = B64.sha256b64("something else");
        String ok = body(human, human, "grant", subject, seen, seen);
        confirm(ok).statusCode(200).body("holder_jkt", equalTo(Jwk.thumbprint(human.jwk()))).body("subject_id", equalTo(subject));
        confirm(ok).statusCode(403);                                                        // spent
        confirm(body(human, human, "grant", subject, seen, else_)).statusCode(403);         // not what the human saw
        confirm(body(other, human, "grant", subject, seen, seen)).statusCode(403);          // another key signed
        confirm(body(human, human, "revoke", subject, seen, seen)).statusCode(400);         // a mandate action is not lent out
        confirm(body(human, human, "esign", subject, seen, seen)).statusCode(400);
        confirm("{}").statusCode(400);
    }
}
