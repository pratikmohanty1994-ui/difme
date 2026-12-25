package dev.difme.offermate;

import static io.restassured.RestAssured.given;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.offermate.jose.Jose;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import java.security.KeyPair;
import java.security.Signature;
import java.util.Map;
import java.util.UUID;

/** One test customer and their phone: requests carry the identity the edge would set; the phone signs and confirms. */
final class Shopper {
    final String sub = "user-" + UUID.randomUUID();
    final KeyPair device = World.ec();

    RequestSpecification as() {
        return given().header("X-Difme-Customer", sub).header("X-Difme-Customer-Phone", "+919876543210").contentType("application/json");
    }

    Response get(String path) {
        return as().get("/v1/offermate" + path);
    }

    Response post(String path, Object body) {
        RequestSpecification r = as().header("Idempotency-Key", UUID.randomUUID().toString());
        if (body != null) r = r.body(body instanceof String s ? s : Jose.JSON.valueToTree(body).toString());
        return r.post("/v1/offermate" + path);
    }

    Response delete(String path) {
        return as().header("Idempotency-Key", UUID.randomUUID().toString()).delete("/v1/offermate" + path);
    }

    ObjectNode holder() {
        ObjectNode jwk = Jose.jwk(device.getPublic());
        ObjectNode h = Jose.JSON.createObjectNode().put("iss", Jose.THUMB_URI + Jose.thumbprint(jwk));
        h.set("jwk", jwk);
        return h;
    }

    String sign(JsonNode payload) throws Exception {
        String input = Jose.b64(Jose.JSON.createObjectNode().put("alg", "ES256").put("typ", "mandate+jwt").toString().getBytes())
                + "." + Jose.b64(payload.toString().getBytes());
        Signature s = Signature.getInstance("SHA256withECDSAinP1363Format");
        s.initSign(device.getPrivate());
        s.update(input.getBytes());
        return input + "." + Jose.b64(s.sign());
    }

    static Map<String, Object> proof(String action, String subject, String digest) {
        return Map.of("action", action, "subject", subject, "eventJws", World.confirm(action, subject, digest), "deviceEat", "eat", "simulated", false);
    }

    /** Sets up an allowance as the app does: draft, sign, confirm, register. Returns its id. */
    String allowance(long perOrder, long monthly) throws Exception {
        JsonNode d = Jose.JSON.readTree(post("/allowance/drafts", Map.of("perOrderMaxMinor", perOrder, "monthlyMaxMinor", monthly, "validDays", 90,
                "holder", holder())).then().statusCode(201).extract().asString());
        String id = d.path("mandateId").asText();
        JsonNode m = d.path("mandate");
        post("/allowance", Map.of("mandateId", id, "jws", sign(m), "proof", proof("register", id, Jose.digest(m)))).then().statusCode(200);
        return id;
    }

    /** The same with a budget: the agent buys on its own inside it, once the card's passkey approved it. */
    String budget(long perOrder, long monthly, String addressId, String cardRef, long minSave) throws Exception {
        return budget(perOrder, monthly, addressId, cardRef, minSave, Map.of());
    }

    String budget(long perOrder, long monthly, String addressId, String cardRef, long minSave, Map<String, Object> rules) throws Exception {
        JsonNode d = json(post("/allowance/drafts", Map.of("perOrderMaxMinor", perOrder, "monthlyMaxMinor", monthly, "validDays", 90, "holder", holder(),
                "budget", Map.of("addressId", addressId, "cardRef", cardRef, "minSaveMinor", minSave, "rules", rules))), 201);
        String id = d.path("mandateId").asText();
        JsonNode m = d.path("mandate");
        post("/allowance", Map.of("mandateId", id, "jws", sign(m), "proof", proof("register", id, Jose.digest(m)))).then().statusCode(200);
        return id;
    }

    String address() throws Exception {
        return Jose.JSON.readTree(post("/addresses", Map.of("label", "Home", "name", "Asha Rao", "line", "12 MG Road, Indiranagar", "city", "Bengaluru",
                "pincode", "560038", "phone", "9876543210")).then().statusCode(201).extract().asString()).path("id").asText();
    }

    JsonNode json(Response r, int status) throws Exception {
        return Jose.JSON.readTree(r.then().statusCode(status).extract().asString());
    }
}
