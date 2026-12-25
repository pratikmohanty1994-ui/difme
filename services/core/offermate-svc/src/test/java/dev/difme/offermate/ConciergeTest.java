package dev.difme.offermate;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.offermate.agent.Orders;
import dev.difme.offermate.agent.Runs;
import dev.difme.offermate.jose.Jose;
import dev.difme.offermate.store.Store;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Bookings, recharges and bills go the way every purchase goes, with what is theirs alone (ADR-047). */
@QuarkusTest
class ConciergeTest {
    @Inject World world;
    @Inject Orders orders;
    @Inject Runs runs;
    @Inject Store store;
    private JsonNode sample;
    private String home;

    @BeforeEach
    void catalogue() throws Exception {
        world.reset();
        orders.kicker(id -> {});
        sample = Jose.JSON.readTree(given().header("X-Difme-Operator", "ops-1").get("/v1/operator/offermate/catalog").then().statusCode(200).extract().asString());
        ObjectNode c = sample.deepCopy();
        c.remove("sample");
        JsonNode p1 = null;
        for (JsonNode p : c.path("products")) if ("p1".equals(p.path("id").asText())) p1 = p;
        String at = p1.path("store").asText();
        for (JsonNode s : c.path("stores")) if (at.equals(s.path("id").asText())) ((ObjectNode) s).put("phoneCheckout", true);
        ObjectNode fly = add(c, p1, "fly", "Mumbai to Goa flight", "plane");
        fly.putObject("booking").put("sort", "flight").put("from", "Mumbai").put("to", "Goa").put("time", "20:05").put("minutes", 105);
        ObjectNode rail = add(c, p1, "rail", "Mumbai to Goa train", "train");
        rail.putObject("booking").put("sort", "train").put("from", "Mumbai").put("to", "Goa").put("time", "20:05").put("minutes", 700);
        add(c, p1, "year", "Example Mobile, a full year", "bill").putObject("bill").put("sort", "mobile").put("account", "mobile number").put("min", 10).put("max", 10).put("digits", true);
        add(c, p1, "power", "Example Power", "bill").putObject("bill").put("sort", "electricity").put("account", "consumer number").put("min", 6).put("max", 13).put("open", true);
        put(c, 200);
    }

    private static ObjectNode add(ObjectNode c, JsonNode like, String id, String name, String kind) {
        ObjectNode p = ((com.fasterxml.jackson.databind.node.ArrayNode) c.path("products")).addObject();
        return p.put("id", id).put("name", name).put("category", "Example").put("store", like.path("store").asText()).put("listMinor", like.path("listMinor").asLong()).put("kind", kind);
    }

    private static void put(JsonNode c, int status) {
        given().header("X-Difme-Operator", "ops-1").contentType("application/json").body(c.toString()).put("/v1/operator/offermate/catalog").then().statusCode(status);
    }

    @AfterEach
    void sampleCatalogue() {
        put(sample, 200);
    }

    private Shopper shopper() throws Exception {
        Shopper s = new Shopper();
        home = s.address();
        String url = s.json(s.post("/cards/enrolments", null), 201).path("consentUrl").asText();
        world.finishEnrolment(url.substring(url.lastIndexOf('/') + 1), "437551", "0015", "Visa");
        String card = s.json(s.get("/cards"), 200).get(0).path("ref").asText();
        s.budget(10_000_000, 20_000_000, home, card, 0, Map.of());
        String page = s.json(s.get("/allowance"), 200).path("allowance").path("budget").path("approvalUrl").asText();
        world.approveOnCard(page.substring(page.lastIndexOf('/') + 1));
        s.json(s.get("/allowance"), 200);
        return s;
    }

    private Shopper partner(int node) throws Exception {
        Shopper p = new Shopper();
        String kyc = p.json(p.post("/partner/kyc", null), 201).path("requestId").asText();
        world.walletAnswers(kyc, "digest-" + java.util.UUID.randomUUID().toString().substring(0, 20), true);
        p.json(p.get("/partner/kyc/" + kyc), 200);
        store.setNodeRef(p.sub, node);
        return p;
    }

    /** Asked inside the budget, taken by the agent, won by partner 7, who starts it: what that partner sees. */
    private JsonNode started(Shopper s, Shopper partner, Map<String, Object> ask, JsonNode[] order) throws Exception {
        JsonNode run = s.json(s.post("/runs", ask), 201);
        assertEquals("CHOOSE", run.path("state").asText(), run.toString());
        String id = run.path("id").asText();
        world.now.addAndGet(15_001);
        runs.carry(s.sub, id);
        runs.carry(s.sub, id);
        String oid = s.json(s.get("/runs/" + id), 200).path("orderId").asText();
        orders.carry(oid);
        JsonNode open = partner.json(partner.get("/partner/purchases"), 200);
        assertEquals(1, open.size(), open.toString());
        assertFalse(open.get(0).has("address") || open.get(0).has("account"), "nothing of the shopper's before it is started: " + open);
        JsonNode t = partner.json(partner.post("/partner/purchases/" + open.get(0).path("id").asText() + "/start", null), 200);
        partner.json(partner.post("/partner/purchases/" + open.get(0).path("id").asText() + "/placed", Map.of("storeOrderId", "PNR-77")), 200);
        orders.carry(oid);
        order[0] = s.json(s.get("/orders/" + oid), 200);
        assertEquals("PLACED", order[0].path("state").asText(), order[0].toString());
        return t;
    }

    private String day(int ahead) {
        return Instant.ofEpochMilli(world.now.get()).atZone(ZoneId.of("Asia/Kolkata")).toLocalDate().plusDays(ahead).toString();
    }

    @Test
    void aBookingIsMadeInTheShoppersNameByAPartnerWhoSeesNoAddress() throws Exception {
        Shopper s = shopper(), p = partner(7);
        try {
            JsonNode[] order = new JsonNode[1];
            JsonNode t = started(s, p, Map.of("productId", "fly", "date", day(2), "people", 1), order);
            assertEquals("", t.path("address").path("line").asText());
            assertEquals("", t.path("address").path("pincode").asText());
            assertTrue(t.path("address").path("phone").asText().length() == 10 && !t.path("address").path("name").asText().isEmpty());
            assertEquals(day(2), order[0].path("product").path("booking").path("date").asText());
            assertEquals("travel", world.intents.getLast().path("order").path("area").asText());
            assertFalse(world.executions.values().toString().contains("12 MG Road"), "where the shopper lives goes nowhere");
        } finally {
            store.setNodeRef(p.sub, 9_107);
        }
    }

    @Test
    void aBookingNeedsADayAndTrainsAreTheShoppersOwn() throws Exception {
        Shopper s = shopper();
        s.post("/runs", Map.of("productId", "fly")).then().statusCode(422);
        s.post("/runs", Map.of("productId", "fly", "date", day(-1), "people", 1)).then().statusCode(422);
        s.post("/runs", Map.of("productId", "rail", "date", day(2), "people", 1)).then().statusCode(422);
        s.post("/runs", Map.of("productId", "p1", "date", day(2), "people", 1)).then().statusCode(422);
        // the proof of a flight later than the hold lasts can't come in time, so no partner is asked
        JsonNode far = s.json(s.post("/runs", Map.of("productId", "fly", "date", day(30), "people", 1)), 201);
        assertFalse(far.path("routes").toString().contains("\"exchange\""), far.toString());
    }

    @Test
    void aRechargesNumberIsSeenOnlyByThePartnerWhoStartsIt() throws Exception {
        Shopper s = shopper(), p = partner(7);
        try {
            JsonNode[] order = new JsonNode[1];
            JsonNode t = started(s, p, Map.of("productId", "year", "account", "9876501234"), order);
            assertEquals("9876501234", t.path("account").asText());
            assertFalse(t.has("address"), "a recharge goes to no address: " + t);
            JsonNode bill = order[0].path("product").path("bill");
            assertEquals("1234", bill.path("ending").asText());
            assertFalse(order[0].toString().contains("9876501234"), "the shopper's own order shows its end only");
            assertFalse(world.intents.toString().contains("9876501234") || world.executions.values().toString().contains("9876501234"), "nor does the exchange get it");
            assertEquals("recharge", world.intents.getLast().path("order").path("area").asText());
            assertFalse(store.orderForWork(order[0].path("id").asText()).orElseThrow().work().contains("9876501234"), "kept sealed");
        } finally {
            store.setNodeRef(p.sub, 9_108);
        }
    }

    @Test
    void aBillTakesItsOwnAmountNoIdentityNumberAndNoWaiting() throws Exception {
        Shopper s = shopper();
        Map<String, Object> ask = new HashMap<>(Map.of("productId", "power", "account", "AB-1234567", "amountMinor", 345_600));
        JsonNode run = s.json(s.post("/runs", ask), 201);
        assertEquals(345_600, run.path("product").path("listMinor").asLong());
        assertEquals("Example Power, ending 4567", run.path("product").path("name").asText());
        for (Map<String, Object> bad : java.util.List.<Map<String, Object>>of(Map.of("account", "123456789012"), Map.of("account", "12"), Map.of("amountMinor", 0), Map.of("maxPayMinor", 300_000))) {
            Map<String, Object> m = new HashMap<>(ask);
            m.putAll(bad);
            s.post("/runs", m).then().statusCode(422);
        }
        ask.remove("amountMinor");
        s.post("/runs", ask).then().statusCode(422);
        s.post("/runs", Map.of("productId", "year", "account", "9876501234", "amountMinor", 345_600)).then().statusCode(422);     // a plan has its price
        s.post("/runs", Map.of("productId", "p1", "account", "9876501234")).then().statusCode(422);
    }

    @Test
    void theAgentsBrowserPaysABillWithItsNumberOnTheSitesForm() throws Exception {
        ObjectNode c = Jose.JSON.readTree(given().header("X-Difme-Operator", "ops-1").get("/v1/operator/offermate/catalog").asString()).deepCopy();
        c.remove("sample");
        String at = null;
        for (JsonNode p : c.path("products")) if ("p11".equals(p.path("id").asText())) at = p.path("store").asText();
        for (JsonNode st : c.path("stores")) if (at.equals(st.path("id").asText())) {
            ((ObjectNode) st).remove("ucp");
            ((ObjectNode) st).putObject("cardForm").put("cart", "http://shop.merchant.svc:8080/pay?item={product}&no={account}&rs={amount}").put("total", "#total").put("pay", "#pay")
                    .put("done", "#order").put("failed", "#failed").put("bank", "#bank").put("merchantId", "HYPERSWITCH");
        }
        for (JsonNode p : c.path("products")) if ("power".equals(p.path("id").asText())) ((ObjectNode) p).put("store", at);
        put(c, 200);
        Shopper s = shopper();
        JsonNode run = s.json(s.post("/runs", Map.of("productId", "power", "account", "AB-1234567", "amountMinor", 6_400_050)), 201);
        String own = null;
        for (JsonNode r : run.path("routes")) if ("own-card".equals(r.path("kind").asText())) own = r.path("id").asText();
        assertTrue(own != null, run.toString());
        s.json(s.post("/runs/" + run.path("id").asText() + "/choice", Map.of("routeId", own)), 200);
        runs.carry(s.sub, run.path("id").asText());
        String oid = s.json(s.get("/runs/" + run.path("id").asText()), 200).path("orderId").asText();
        orders.carry(oid);
        orders.carry(oid);
        JsonNode job = world.browserJobs.get(oid);
        assertEquals("AB-1234567", job.path("account").asText(), String.valueOf(s.json(s.get("/orders/" + oid), 200)));
        assertEquals("64000.50", job.path("amount").asText(), "the bill's amount in rupees; the total to pay is checked on its own");
    }

    /** What ci/offermate-check.py asks on a cluster, of the same simulated desk (services/scheme-sim/internal/samplemarket). */
    @Test
    void theSimulatedDeskIsAskedForSeatsAndBillsWithoutABudget() throws Exception {
        put(Jose.JSON.readTree(java.nio.file.Files.readString(java.nio.file.Path.of("../../scheme-sim/internal/samplemarket/testdata/catalogue.json"))), 200);
        Shopper s = new Shopper();
        JsonNode bus = s.json(s.post("/runs", Map.of("productId", "juniper-bus", "date", day(2), "people", 2)), 201).path("product");
        assertEquals(90_000, bus.path("listMinor").asLong());
        assertEquals(day(2), bus.path("booking").path("date").asText());
        JsonNode bill = s.json(s.post("/runs", Map.of("productId", "juniper-power", "account", "CK-0a1b2c3d", "amountMinor", 345_650)), 201);
        assertEquals("2c3d", bill.path("product").path("bill").path("ending").asText());
        assertFalse(bill.toString().contains("CK-0a1b2c3d"));
        for (Map<String, Object> bad : java.util.List.<Map<String, Object>>of(Map.of("productId", "juniper-bus", "date", day(2), "people", 10), Map.of("productId", "juniper-power", "account", "CK-0a1b2c3d"),
                Map.of("productId", "juniper-power", "account", "234567890124", "amountMinor", 345_650), Map.of("productId", "juniper-plan", "account", "98765")))
            s.post("/runs", bad).then().statusCode(422);
    }

    @Test
    void aPartnersAreasAreTheirFirstRuleAtTheExchange() throws Exception {
        Shopper p = partner(9_201);
        String url = p.json(p.post("/cards/enrolments", null), 201).path("consentUrl").asText();
        world.finishEnrolment(url.substring(url.lastIndexOf('/') + 1), "437551", "0015", "Visa");
        String card = p.json(p.get("/cards"), 200).get(0).path("ref").asText(), notice = p.json(p.get("/partner"), 200).path("notice").path("version").asText();
        Map<String, Object> m = new HashMap<>(Map.of("cardRef", card, "limitMinor", 1_000_000, "maxPerOrderMinor", 500_000, "minYieldPct", 5, "validityDays", 7, "noticeVersion", notice));
        m.put("customRules", Map.of("fields", java.util.List.of(), "rules", java.util.List.of(Map.of("tests", Map.of("amount", "> 9000"), "action", "FLAG")), "defaultAction", "APPROVE"));
        for (Object bad : new Object[] {java.util.List.of(), java.util.List.of("loans"), java.util.List.of("ride", "ride")}) {
            m.put("areas", bad);
            p.post("/partner/mandates", m).then().statusCode(422);
        }
        m.put("areas", java.util.List.of("shopping", "travel"));
        JsonNode made = p.json(p.post("/partner/mandates", m), 201);
        assertEquals("[\"shopping\",\"travel\"]", made.path("areas").toString());
        assertTrue(made.path("history").get(0).path("text").asText().startsWith("Mandate set up"), made.toString());
        JsonNode onCard = world.partnerCardMandates.get(world.exchangeMandates.get(made.path("mandateId").asLong()).path("nodeRef").asInt());
        assertEquals("5000.00", onCard.path("maxPerPurchase").asText(), "the card holds the same limit per order: " + onCard);
        assertEquals("Shopping, Flights and buses", onCard.path("merchantCategory").asText());
        assertEquals(1, onCard.path("quantity").asInt());
        JsonNode table = world.exchangeMandates.get(made.path("mandateId").asLong()).path("request").path("customRules");
        assertEquals("area", table.at("/fields/0/expr").asText());
        assertEquals("not(\"shopping\", \"travel\")", table.at("/rules/0/tests/earnIn").asText());
        assertEquals("REJECT", table.at("/rules/0/action").asText());
        assertEquals("FLAG", table.at("/rules/1/action").asText(), "their own rules follow");
    }
}
