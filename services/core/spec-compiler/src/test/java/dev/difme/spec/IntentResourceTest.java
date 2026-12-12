package dev.difme.spec;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

@QuarkusTest
class IntentResourceTest {
    static final String XFCC = "By=spiffe://difme.local/ns/spec/sa/spec-compiler;Hash=0;URI=spiffe://difme.local/ns/partner-agent/sa/partner-agent";

    static String accountOpen(String intent, String order) {
        String a = "\"intent_id\":\"" + intent + "\"", b = "\"open_mandate_id\":\"" + TestPorts.MANDATE + "\"",
                c = "\"objective\":\"Open a savings account\",\"pack\":\"account-open\",\"collateral_bond_minor\":0,\"expires_at\":3000000000";
        return order.equals("abc") ? "{" + a + "," + b + "," + c + "}" : "{" + c + ", " + b + ", " + a + "}";
    }

    @Test
    void lists_what_can_be_asked_for() {
        given().get("/v1/templates").then().statusCode(200)
                .body("in_house.pack", hasItem("account-open"))
                .body("market.template", hasItem("allocation-3"))
                .body("market.template", hasItem("schedule-4"));
    }

    @Test
    void routes_in_house_and_the_same_request_in_another_order_is_the_same_round() {
        String id = "01930002-0000-7000-8000-000000000002";
        given().header("X-Forwarded-Client-Cert", XFCC).body(accountOpen(id, "abc")).post("/v1/intents").then().statusCode(200)
                .body("route", equalTo("in_house")).body("round", equalTo(1))
                .body("in_house.closed_mandates", equalTo("/v1/mandates/" + TestPorts.MANDATE + "/closed"));
        given().header("X-Forwarded-Client-Cert", XFCC).body(accountOpen(id, "cba")).post("/v1/intents").then().statusCode(200).body("round", equalTo(1));
        given().get("/v1/intents/" + id).then().statusCode(200).body("rounds.size()", equalTo(1)).body("rounds[0].route", equalTo("in_house"));
    }

    @Test
    void refuses_what_cannot_be_decided() {
        String id = "01930003-0000-7000-8000-000000000003";
        given().body(accountOpen(id, "abc")).post("/v1/intents").then().statusCode(403);
        given().header("X-Forwarded-Client-Cert", XFCC).body("[1]").post("/v1/intents").then().statusCode(400);
        given().header("X-Forwarded-Client-Cert", XFCC).body(accountOpen(id, "abc").replace("{", "{\"extra\":1,")).post("/v1/intents").then().statusCode(400);
        given().header("X-Forwarded-Client-Cert", XFCC).body(accountOpen(id, "abc").replace("Open a savings account", "\\u0007"))
                .post("/v1/intents").then().statusCode(400);
        given().get("/v1/intents/" + id).then().statusCode(404);
        given().get("/v1/intents/not-a-uuid").then().statusCode(400);
    }

    @Test
    void an_unknown_mandate_is_route_none_and_recorded() {
        String id = "01930004-0000-7000-8000-000000000004";
        given().header("X-Forwarded-Client-Cert", XFCC).body(accountOpen(id, "abc").replace(TestPorts.MANDATE, "01930009-0000-7000-8000-000000000009"))
                .post("/v1/intents").then().statusCode(200).body("route", equalTo("none")).body("status", equalTo("refused"));
        given().get("/v1/intents/" + id).then().statusCode(200).body("rounds[0].route", equalTo("none"));
    }
}
