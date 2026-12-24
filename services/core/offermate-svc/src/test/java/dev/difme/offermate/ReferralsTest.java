package dev.difme.offermate;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.offermate.agent.Orders;
import dev.difme.offermate.jose.Jose;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A store that pays for sales knows which ones came from OfferMate, by a click id that says nothing about the shopper. */
@QuarkusTest
class ReferralsTest {
    static final String KEY = "test-postback-key-0123456789";

    @Inject World world;
    @Inject Orders orders;
    private String before;

    @BeforeEach
    void reset() throws Exception {
        world.reset();
        orders.kicker(id -> {});
        before = operator("/catalog").toString();
    }

    @AfterEach
    void restore() {
        put(before).then().statusCode(200);
    }

    private static JsonNode operator(String path) throws Exception {
        return Jose.JSON.readTree(given().header("X-Difme-Operator", "ops-1").get("/v1/operator/offermate" + path).then().statusCode(200).extract().asString());
    }

    private static io.restassured.response.Response put(String catalogue) {
        return given().header("X-Difme-Operator", "ops-1").contentType("application/json").body(catalogue).put("/v1/operator/offermate/catalog");
    }

    private io.restassured.response.Response agree(String store, String link, boolean agentOrders) throws Exception {
        ObjectNode c = (ObjectNode) Jose.JSON.readTree(before);
        for (JsonNode s : c.path("stores")) if (store.equals(s.path("id").asText()))
            ((ObjectNode) s).putObject("affiliate").put("network", "testnet").put("publisherId", "pub-77").put("link", link).put("agentOrders", agentOrders);
        return put(c.toString());
    }

    private static io.restassured.response.Response report(String click, String order, String status, String sale, String commission) {
        return given().header("Authorization", "Bearer " + KEY).queryParam("click", click).queryParam("order", order).queryParam("status", status)
                .queryParam("sale", sale).queryParam("commission", commission).get("/v1/referrals/testnet/postback");
    }

    private String visit(Shopper s) throws Exception {
        String url = s.json(s.post("/referrals", Map.of("productId", "p1")), 201).path("url").asText();
        return url.replaceAll(".*[?&]sub=([0-9a-f]{32}).*", "$1");
    }

    @Test
    void aVisitIsTrackedOnlyWhereTheStorePaysAndSaysNothingAboutTheShopper() throws Exception {
        Shopper s = new Shopper();
        JsonNode plain = s.json(s.post("/referrals", Map.of("productId", "p1")), 201);
        assertFalse(plain.path("tracked").asBoolean());
        assertEquals("https://flipkart.com/", plain.path("url").asText());
        assertEquals(0, s.json(s.get("/referrals"), 200).size());

        agree("flipkart", "https://go.testnet.example/d?pub=pub-77&sub={click}&to={url}", false).then().statusCode(200);
        String page = "https://www.flipkart.com/a-phone/p/itm1?pid=2&x=a b".replace(" ", "%20");
        JsonNode r = s.json(s.post("/referrals", Map.of("url", page)), 201);
        assertTrue(r.path("tracked").asBoolean());
        URI u = new URI(r.path("url").asText());
        assertEquals("go.testnet.example", u.getHost());
        String[] q = u.getRawQuery().split("&");
        assertTrue(q[1].matches("sub=[0-9a-f]{32}"), u.toString());
        assertEquals("to=" + page, URLDecoder.decode(q[2], StandardCharsets.UTF_8));
        assertFalse(r.toString().contains(s.sub), "no customer id leaves");
        JsonNode mine = s.json(s.get("/referrals"), 200);
        assertEquals("OPENED", mine.path(0).path("state").asText());
        Shopper stranger = new Shopper();
        assertEquals(0, stranger.json(stranger.get("/referrals"), 200).size());

        JsonNode shown = s.json(s.get("/catalog"), 200);
        assertFalse(shown.toString().contains("pub-77"), "the agreement's terms are the operator's");
        assertTrue(shown.toString().contains("\"earns\":true"));
        s.post("/referrals", Map.of("url", "https://evil.example/flipkart.com")).then().statusCode(422);
        s.post("/referrals", "{}").then().statusCode(400);

        agree("flipkart", "?affid=pub-77&affExtParam1={click}", false).then().statusCode(200);
        assertTrue(s.json(s.post("/referrals", Map.of("url", page)), 201).path("url").asText().matches(".*pid=2&x=a%20b&affid=pub-77&affExtParam1=[0-9a-f]{32}"));
        for (String bad : new String[] {"http://go.example/d?u={url}&c={click}", "https://go.example/d?u={url}", "https://{url}/d?c={click}", "https://go.example/d?c={click}", "?a={click}#x", "?a={click}&u={url}"})
            agree("flipkart", bad, false).then().statusCode(422);
    }

    @Test
    void onlyTheNetworkReportsAndReportsAreIdempotentAndFinal() throws Exception {
        agree("flipkart", "https://go.testnet.example/d?sub={click}&to={url}", false).then().statusCode(200);
        Shopper s = new Shopper();
        String click = visit(s), other = visit(s);
        String o = "OD-" + click.substring(0, 8);
        given().queryParam("click", click).queryParam("order", o).queryParam("status", "pending").queryParam("sale", "10").queryParam("commission", "1")
                .get("/v1/referrals/testnet/postback").then().statusCode(401);
        given().queryParam("key", KEY).queryParam("click", click).get("/v1/referrals/other/postback").then().statusCode(401);
        report("0".repeat(32), o, "pending", "10", "1").then().statusCode(404);
        report(click, o, "paid", "10", "1").then().statusCode(422);
        report(click, o, "pending", "10", "11").then().statusCode(422);
        report(click, o, "pending", "-10", "1").then().statusCode(422);
        report(click, o, "pending", "99999999", "1").then().statusCode(422);

        Consumer<String> now = want -> {
            try {
                assertEquals(want, s.json(s.get("/referrals"), 200).findValues("state").stream().map(JsonNode::asText).filter(x -> !x.equals("OPENED")).findFirst().orElse(""));
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        };
        report(click, o, "pending", "1499.50", "74.975").then().statusCode(200);
        report(click, o, "pending", "1499.50", "74.975").then().statusCode(200);
        now.accept("PENDING");
        report(other, o, "approved", "1499.50", "74").then().statusCode(404);                 // the order is another visit's
        assertEquals("CONFIRMED", report(click, o, "approved", "1499.50", "74.975").jsonPath().getString("state"));
        assertEquals("CONFIRMED", report(click, o, "pending", "1", "1").jsonPath().getString("state"), "a late repeat doesn't undo it");
        JsonNode total = null;
        for (JsonNode t : operator("/referrals")) if ("CONFIRMED".equals(t.path("state").asText())) total = t;
        assertTrue(total != null && total.path("saleMinor").asLong() == 149_950 && total.path("commissionMinor").asLong() == 7_498, String.valueOf(total));
        assertEquals("REJECTED", report(click, o, "cancelled", "1499.50", "0").jsonPath().getString("state"));
        assertEquals("REJECTED", report(click, o, "approved", "1499.50", "74").jsonPath().getString("state"), "rejected is final");
        now.accept("REJECTED");
    }

    @Test
    void theAgentsOwnCheckoutTellsTheStoreOnlyWhenTheAgreementCoversIt() throws Exception {
        for (boolean covered : new boolean[] {false, true}) {
            agree("difme-shop", "?ref=pub-77&click={click}", covered).then().statusCode(200);
            Shopper s = new Shopper();
            String allowance = s.allowance(10_000_000, 20_000_000), home = s.address();
            String page = s.json(s.post("/cards/enrolments", null), 201).path("consentUrl").asText();
            world.finishEnrolment(page.substring(page.lastIndexOf('/') + 1), "437551", "0015", "Visa");
            s.json(s.get("/cards"), 200);
            String id = s.json(s.post("/runs", Map.of("productId", "p11")), 201).path("id").asText();
            s.json(s.post("/runs/" + id + "/choice", Map.of("routeId", "own-card-o11")), 200);
            JsonNode draft = s.json(s.post("/runs/" + id + "/approval/draft", Map.of("addressId", home)), 201);
            String oid = s.json(s.post("/runs/" + id + "/approval", Map.of("proof", Shopper.proof("approve", allowance, draft.path("digest").asText()))), 200).path("id").asText();
            orders.carry(oid);
            String card = s.json(s.get("/orders/" + oid), 200).path("cardApproval").path("url").asText();
            // the agreement ends meanwhile: the order's checkout stays the one it started with
            put(before).then().statusCode(200);
            world.approveOnCard(card.substring(card.lastIndexOf('/') + 1));
            orders.carry(oid);
            assertEquals("PLACED", s.json(s.get("/orders/" + oid), 200).path("state").asText());
            JsonNode said = world.lastCheckout.path("attribution");
            if (!covered) {
                assertTrue(said.isMissingNode(), said.toString());
                continue;
            }
            assertEquals("offermate", said.path("source").asText());
            assertEquals("pub-77", said.path("publisher_id").asText());
            assertFalse(said.toString().contains(s.sub));
            assertEquals(0, s.json(s.get("/referrals"), 200).size(), "it is in the shopper's orders already");
            assertEquals("PENDING", report(said.path("click_id").asText(), "ord-" + oid, "pending", "4499.10", "90").jsonPath().getString("state"));
        }
    }
}
