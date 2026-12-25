package dev.difme.offermate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import dev.difme.offermate.agent.Orders;
import dev.difme.offermate.jose.Jose;
import dev.difme.offermate.store.Db;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The shopper's whole flow through the API, over the in-memory DIFME (World). */
@QuarkusTest
class ShopperFlowTest {
    static final long PER_ORDER = 10_000_000, MONTHLY = 20_000_000;

    @Inject World world;
    @Inject Orders orders;
    @Inject Db db;

    @BeforeEach
    void reset() {
        world.reset();
        orders.kicker(id -> {});                                // the tests carry orders on themselves
    }

    /** Ask for p1 (₹69,999 at Flipkart; HDFC 10% up to ₹5,000) and take it to the approval step. */
    private JsonNode toApproval(Shopper s) throws Exception {
        JsonNode run = s.json(s.post("/runs", Map.of("productId", "p1")), 201);
        assertEquals("CHOOSE", run.path("state").asText(), run.toString());
        String id = run.path("id").asText();
        s.json(s.post("/runs/" + id + "/choice", Map.of("routeId", run.path("recommended").asText())), 200);
        JsonNode got = s.json(s.get("/runs/" + id), 200);
        assertEquals("APPROVE", got.path("state").asText(), got.toString());
        return got;
    }

    @Test
    void theAgentFindsTheDealTheShopperApprovesAndAPartnerBuysIt() throws Exception {
        Shopper s = new Shopper();
        String allowance = s.allowance(PER_ORDER, MONTHLY);
        String home = s.address();

        JsonNode run = s.json(s.post("/runs", Map.of("productId", "p1")), 201);
        assertEquals("CHOOSE", run.path("state").asText());
        JsonNode route = run.path("routes").path(0);
        assertEquals("exchange", route.path("kind").asText());
        assertEquals("HDFC Bank", route.path("offer").path("bank").asText());
        // d = 714 bps of ₹69,999 as the exchange rounds it (₹4,997.93); F = 10% of it; the shopper keeps at least half of d
        assertEquals(499_793, route.path("discountMinor").asLong());
        assertEquals(49_979, route.path("feeMinor").asLong());
        assertEquals(199_917, route.path("maxYieldMinor").asLong());
        assertEquals(6_750_003, route.path("payAtMostMinor").asLong());
        assertEquals(249_897, route.path("saveAtLeastMinor").asLong());
        JsonNode door = world.frontDoorIntents.getLast();
        assertEquals(allowance, door.path("open_mandate_id").asText());
        assertEquals("fr01-buy", door.path("pack").asText());

        String id = run.path("id").asText();
        JsonNode auction = s.json(s.post("/runs/" + id + "/choice", Map.of("routeId", route.path("id").asText())), 200);
        assertEquals("AUCTION", auction.path("state").asText());
        JsonNode intent = world.intents.getLast();
        assertTrue(intent.path("offerSanctioned").asBoolean());
        assertEquals(714, intent.path("discountBps").asInt());
        assertEquals(6_750_003, intent.path("maxPriceMinor").asLong());
        assertEquals(199_917, intent.path("maxYieldMinor").asLong());
        assertEquals(1.0, intent.path("fraudFeatures").path("newDeviceFlag").asDouble());
        assertEquals("flipkart", intent.path("order").path("merchant").asText());

        JsonNode deal = s.json(s.get("/runs/" + id), 200);
        assertEquals("APPROVE", deal.path("state").asText());
        JsonNode award = deal.path("deal").path("award");
        assertEquals(7, award.path("winner").path("nodeRef").asInt());
        assertEquals("ESTABLISHED", award.path("winner").path("tier").asText());
        assertEquals(6_749_903, award.path("split").path("bMinor").asLong());
        assertEquals("COLD_START", deal.path("deal").path("bids").path(1).path("tier").asText());
        assertTrue(world.executions.isEmpty(), "nothing is bought and no address leaves before the shopper approves");

        JsonNode draft = s.json(s.post("/runs/" + id + "/approval/draft", Map.of("addressId", home)), 201);
        assertEquals(allowance, draft.path("mandateId").asText());
        assertEquals(6_749_903, draft.path("amountMinor").asLong());
        String closed = draft.path("closedMandateId").asText();
        JsonNode order = s.json(s.post("/runs/" + id + "/approval",
                Map.of("proof", Shopper.proof("approve", allowance, draft.path("digest").asText()))), 200);
        assertEquals(closed, order.path("id").asText());
        assertEquals("HELD", order.path("state").asText());
        assertEquals(6_749_903L, world.spent.get(allowance));
        JsonNode done = s.json(s.get("/runs/" + id), 200);
        assertEquals("DONE", done.path("state").asText());
        assertEquals(closed, done.path("orderId").asText());
        s.get("/orders/" + closed + "/evidence").then().statusCode(404);

        orders.carry(closed);
        JsonNode placed = s.json(s.get("/orders/" + closed), 200);
        assertEquals("PLACED", placed.path("state").asText(), placed.toString());
        assertEquals(7, placed.path("boughtBy").asInt());
        assertEquals("Bengaluru", placed.path("deliverTo").path("city").asText());
        assertFalse(placed.toString().contains("MG Road"), "the order shows the city, never the street");
        JsonNode ship = world.executions.get(placed.path("auctionId").asLong()).path("shipTo");
        assertEquals("Asha Rao", ship.path("recipient").asText());
        assertEquals("12 MG Road, Indiranagar", ship.path("addressLine").path(0).asText());
        assertEquals("+919876543210", ship.path("phone").asText());
        assertEquals("IN", ship.path("country").asText());

        JsonNode evidence = s.json(s.get("/orders/" + closed + "/evidence"), 200);
        assertTrue(evidence.path("verdict").path("seal").asBoolean());
        assertFalse(evidence.toString().contains("never shown"), "artifact payloads stay at the exchange");

        JsonNode delivered = s.json(s.post("/orders/" + closed + "/sim/delivery", null), 200);
        assertEquals("DELIVERED", delivered.path("state").asText(), delivered.toString());
        assertEquals(World.T0 + 7 * 86_400_000L, delivered.path("yieldReleaseAtMs").asLong());

        // Asking refunds nothing, and the shopper may change their mind, until the store confirms.
        JsonNode asked = s.json(s.post("/orders/" + closed + "/returns", Map.of("fractionBps", 5_000)), 200);
        assertEquals("DELIVERED", asked.path("state").asText());
        assertEquals(5_000, asked.path("returning").path("fractionBps").asInt());
        assertTrue(asked.path("refund").isMissingNode() && world.releases.isEmpty(), "nothing is refunded on the shopper's word");
        s.post("/orders/" + closed + "/returns", Map.of("fractionBps", 10_000)).then().statusCode(409);
        assertTrue(s.json(s.delete("/orders/" + closed + "/returns"), 200).path("returning").isMissingNode());
        s.post("/orders/" + closed + "/sim/return", null).then().statusCode(409);
        s.post("/orders/" + closed + "/returns/dispute", Map.of("carrier", "Blue Dart", "trackingRef", "BD-12345678")).then().statusCode(409);

        // Sent back, not confirmed: the shopper says how, the money stays held, and a decision against them says why.
        s.json(s.post("/orders/" + closed + "/returns", Map.of("fractionBps", 10_000)), 200);
        s.post("/orders/" + closed + "/returns/dispute", Map.of("carrier", "Blue Dart", "trackingRef", "x")).then().statusCode(422);
        JsonNode disputed = s.json(s.post("/orders/" + closed + "/returns/dispute", Map.of("carrier", "Blue Dart", "trackingRef", "BD-12345678")), 200);
        assertEquals(World.T0, disputed.path("returning").path("disputedAtMs").asLong());
        s.post("/orders/" + closed + "/returns/dispute", Map.of("carrier", "Blue Dart", "trackingRef", "BD-12345678")).then().statusCode(409);
        world.returning.get(disputed.path("auctionId").asLong()).put("state", "DECIDED_KEEP").putObject("decision").put("reason", "the courier has no such parcel");
        world.now.addAndGet(60_000);
        JsonNode refusedReturn = s.json(s.get("/orders/" + closed), 200);
        assertTrue(refusedReturn.path("returning").isMissingNode());
        assertTrue(refusedReturn.toString().contains("couldn't accept it: the courier has no such parcel"), refusedReturn.toString());

        s.json(s.post("/orders/" + closed + "/returns", Map.of("fractionBps", 10_000)), 200);
        JsonNode returned = s.json(s.post("/orders/" + closed + "/sim/return", null), 200);
        assertEquals("RETURNED", returned.path("state").asText());
        assertEquals(6_749_903, returned.path("refund").path("buyerRefundMinor").asLong());
        assertTrue(world.releases.contains(closed + ":payment_reversed"), world.releases.toString());
        JsonNode a = s.json(s.get("/allowance"), 200).path("allowance");
        assertEquals(0, a.path("spentMinor").asLong(), "a full return gives the allowance back");

        List<String> states = new ArrayList<>();
        returned.path("events").forEach(e -> states.add(e.path("state").asText()));
        assertEquals(List.of("HELD", "BUYING", "PLACED", "DELIVERED", "DELIVERED", "DELIVERED", "DELIVERED", "DELIVERED", "DELIVERED", "DELIVERED", "RETURNED"), states);
        assertTrue(s.json(s.get("/notices"), 200).size() >= 4);
    }

    @Test
    void addressesAreSealedAtRest() throws Exception {
        Shopper s = new Shopper();
        String id = s.address();
        String sealed = db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT sealed FROM om_address WHERE id = ?")) {
                p.setString(1, id);
                try (ResultSet r = p.executeQuery()) {
                    r.next();
                    return r.getString(1);
                }
            }
        });
        assertFalse(sealed.contains("MG Road") || new String(Jose.unb64(sealed)).contains("MG Road"));
        assertEquals("12 MG Road, Indiranagar", s.json(s.get("/addresses"), 200).path(0).path("line").asText());
        // bound to its owner and its id: the same ciphertext under another row does not open
        db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("UPDATE om_address SET customer = 'someone-else' WHERE id = ?")) {
                p.setString(1, id);
                return p.executeUpdate();
            }
        });
        given("someone-else").get("/v1/offermate/addresses").then().statusCode(500);
    }

    private static io.restassured.specification.RequestSpecification given(String sub) {
        return io.restassured.RestAssured.given().header("X-Difme-Customer", sub);
    }

    @Test
    void onlyTheShoppersOwnApprovalBuys() throws Exception {
        Shopper s = new Shopper();
        String allowance = s.allowance(PER_ORDER, MONTHLY);
        String home = s.address();
        String id = toApproval(s).path("id").asText();
        JsonNode draft = s.json(s.post("/runs/" + id + "/approval/draft", Map.of("addressId", home)), 201);
        String digest = draft.path("digest").asText();

        Map<String, Object> simulated = Map.of("action", "approve", "subject", allowance, "eventJws", "x", "deviceEat", "y", "simulated", true);
        s.post("/runs/" + id + "/approval", Map.of("proof", simulated)).then().statusCode(403);
        s.post("/runs/" + id + "/approval", Map.of("proof", Shopper.proof("register", allowance, digest))).then().statusCode(403);
        // a confirmation of another digest: vc-mandate-svc refuses it, nothing is reserved, the run waits for a new approval
        s.post("/runs/" + id + "/approval", Map.of("proof", Shopper.proof("approve", allowance, "x".repeat(43)))).then().statusCode(403);
        assertEquals("APPROVE", s.json(s.get("/runs/" + id), 200).path("state").asText());
        assertTrue(s.json(s.get("/orders"), 200).isEmpty());
        assertEquals(null, world.spent.get(allowance));
        // the refused approval used the prepared mandate up: the shopper reviews it again
        s.post("/runs/" + id + "/approval", Map.of("proof", Shopper.proof("approve", allowance, digest))).then().statusCode(409);
        JsonNode again = s.json(s.post("/runs/" + id + "/approval/draft", Map.of("addressId", home)), 201);
        s.json(s.post("/runs/" + id + "/approval", Map.of("proof", Shopper.proof("approve", allowance, again.path("digest").asText()))), 200);
    }

    @Test
    void whenTheMandateServiceIsDownTheApprovalIsKeptAndCarriedOnLater() throws Exception {
        Shopper s = new Shopper();
        String allowance = s.allowance(PER_ORDER, MONTHLY);
        String home = s.address();
        String id = toApproval(s).path("id").asText();
        JsonNode draft = s.json(s.post("/runs/" + id + "/approval/draft", Map.of("addressId", home)), 201);
        world.vcDown = true;
        JsonNode order = s.json(s.post("/runs/" + id + "/approval", Map.of("proof", Shopper.proof("approve", allowance, draft.path("digest").asText()))), 200);
        assertEquals("HELD", order.path("state").asText());
        String oid = order.path("id").asText();
        orders.carry(oid);
        assertEquals("HELD", s.json(s.get("/orders/" + oid), 200).path("state").asText());
        assertTrue(world.executions.isEmpty(), "nothing is bought before the allowance reserved it");
        world.vcDown = false;
        orders.carry(oid);
        assertEquals("PLACED", s.json(s.get("/orders/" + oid), 200).path("state").asText());
    }

    @Test
    void whenNoPartnerCanBuyTheHoldIsReleasedAndTheAllowanceGivenBack() throws Exception {
        Shopper s = new Shopper();
        String allowance = s.allowance(PER_ORDER, MONTHLY);
        String home = s.address();
        String id = toApproval(s).path("id").asText();
        JsonNode draft = s.json(s.post("/runs/" + id + "/approval/draft", Map.of("addressId", home)), 201);
        String oid = s.json(s.post("/runs/" + id + "/approval", Map.of("proof", Shopper.proof("approve", allowance, draft.path("digest").asText()))), 200)
                .path("id").asText();
        world.fulfilled = false;
        orders.carry(oid);
        JsonNode failed = s.json(s.get("/orders/" + oid), 200);
        assertEquals("FAILED", failed.path("state").asText());
        assertEquals("REFUNDED", failed.path("hold").path("state").asText());
        assertTrue(world.releases.contains(oid + ":payment_failed"));
        assertEquals(0, s.json(s.get("/allowance"), 200).path("allowance").path("spentMinor").asLong());
    }

    @Test
    void theAgentSaysWhenItCannotHelp() throws Exception {
        Shopper s = new Shopper();
        JsonNode none = s.json(s.post("/runs", Map.of("productId", "p1")), 201);
        assertEquals("NEEDS_ALLOWANCE", none.path("state").asText());
        JsonNode loan = s.json(s.post("/runs", Map.of("text", "get me a personal loan")), 201);
        assertEquals("UNSUPPORTED", loan.path("state").asText());
        for (String later : new String[] {"book a flight to Goa", "recharge my mobile"}) {      // served, but it needs a day or a number
            JsonNode more = s.json(s.post("/runs", Map.of("text", later)), 201);
            assertEquals("NO_DEAL", more.path("state").asText());
            assertTrue(more.path("note").asText().contains("Open "), more.toString());
        }
        JsonNode unknown = s.json(s.post("/runs", Map.of("text", "zzqx")), 201);
        assertEquals("NO_DEAL", unknown.path("state").asText());

        s.allowance(PER_ORDER, MONTHLY);
        JsonNode link = s.json(s.post("/runs", Map.of("link", "https://www.amazon.in/Noise-Cancelling-Headphones/dp/B0X1#reviews",
                "title", "", "listMinor", 2_499_000)), 201);
        assertEquals("CHOOSE", link.path("state").asText(), link.toString());
        assertEquals("Noise Cancelling Headphones", link.path("product").path("name").asText());
        assertEquals("https://www.amazon.in/Noise-Cancelling-Headphones/dp/B0X1", link.path("product").path("url").asText());
        s.post("/runs", Map.of("link", "https://evil.example/x", "title", "x", "listMinor", 100_000)).then().statusCode(422);
        // too dear for the allowance: the agent says so instead of opening an auction
        Shopper small = new Shopper();
        small.allowance(1_000_000, 2_000_000);
        JsonNode dear = small.json(small.post("/runs", Map.of("productId", "p1")), 201);
        assertEquals("NEEDS_ALLOWANCE", dear.path("state").asText());
        // the exchange's own checks refuse the intent
        world.exchangeFindings = true;
        JsonNode run = s.json(s.post("/runs", Map.of("productId", "p1")), 201);
        JsonNode refused = s.json(s.post("/runs/" + run.path("id").asText() + "/choice", Map.of("routeId", run.path("recommended").asText())), 200);
        assertEquals("NO_DEAL", refused.path("state").asText());
        assertEquals("The risk check didn't pass.", refused.path("note").asText());
        world.exchangeFindings = false;
        world.noAward = true;
        JsonNode r2 = s.json(s.post("/runs", Map.of("productId", "p1")), 201);
        s.json(s.post("/runs/" + r2.path("id").asText() + "/choice", Map.of("routeId", r2.path("recommended").asText())), 200);
        assertEquals("NO_DEAL", s.json(s.get("/runs/" + r2.path("id").asText()), 200).path("state").asText());
    }

    @Test
    void theAuctionIsWaitedFor() throws Exception {
        Shopper s = new Shopper();
        s.allowance(PER_ORDER, MONTHLY);
        JsonNode run = s.json(s.post("/runs", Map.of("productId", "p1")), 201);
        String id = run.path("id").asText();
        world.auctionOpen = true;
        s.json(s.post("/runs/" + id + "/choice", Map.of("routeId", run.path("recommended").asText())), 200);
        assertEquals("AUCTION", s.json(s.get("/runs/" + id), 200).path("state").asText());
        world.auctionOpen = false;
        assertEquals("APPROVE", s.json(s.get("/runs/" + id), 200).path("state").asText());
        s.post("/runs/" + id + "/choice", Map.of("routeId", run.path("recommended").asText())).then().statusCode(409);
    }
}
