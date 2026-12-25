package dev.difme.offermate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import dev.difme.offermate.agent.Orders;
import dev.difme.offermate.jose.Jose;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The shopper's own card: at a store that sells through UCP, the agent buys with the shopper's enrolled card when an
 * offer there is for its bank. The shopper approves on the phone (the closed mandate) and then with the card's passkey
 * (the agent PSP's one-purchase mandate); only then does the agent check out at the store, signed, with the address.
 */
@QuarkusTest
class OwnCardTest {
    static final long PER_ORDER = 10_000_000, MONTHLY = 20_000_000;
    /** p11 at DIFME shop: ₹4,999; HDFC cards 10% off (₹499.90), so ₹4,499.10 with the shopper's own HDFC card. */
    static final long PAY = 449_910;

    @Inject World world;
    @Inject Orders orders;
    @Inject dev.difme.offermate.agent.Catalogue catalogue;
    private JsonNode sample;

    @BeforeEach
    void reset() {
        world.reset();
        orders.kicker(id -> {});
    }

    private String hdfcCard(Shopper s) throws Exception {
        String url = s.json(s.post("/cards/enrolments", null), 201).path("consentUrl").asText();
        String page = url.substring(url.lastIndexOf('/') + 1);
        world.finishEnrolment(page, "437551", "0015", "Visa");
        return s.json(s.get("/cards"), 200).get(0).path("ref").asText();
    }

    /** Carries the order to the card's approval: the agent PSP mandate the shopper is asked to approve. */
    private String toCardApproval(Shopper s, String oid) throws Exception {
        orders.carry(oid);
        String url = s.json(s.get("/orders/" + oid), 200).path("cardApproval").path("url").asText();
        return url.substring(url.lastIndexOf('/') + 1);
    }

    /** The sample's watch: ₹12,999, a ₹500 coupon, then HDFC's 10% up to ₹1,000, and ₹99 for delivery. */
    @Test
    void aCouponAndTheDeliveryChargeAreInWhatTheShopperApprovesAndTheStoreAsks() throws Exception {
        Shopper s = new Shopper();
        String allowance = s.allowance(PER_ORDER, MONTHLY);
        String home = s.address();
        hdfcCard(s);
        long pay = 1_299_900 - 50_000 - 100_000 + 9_900;
        JsonNode run = s.json(s.post("/runs", Map.of("productId", "p12")), 201);
        JsonNode product = run.path("product");
        assertEquals(1_249_900, product.path("listMinor").asLong(), run.toString());
        assertEquals("WEAR500", product.path("coupon").path("code").asText());
        assertEquals(50_000, product.path("coupon").path("offMinor").asLong());
        assertEquals(9_900, product.path("deliveryMinor").asLong());
        JsonNode own = run.path("routes").path(0), partner = run.path("routes").path(1);
        assertEquals("own-card", own.path("kind").asText());
        assertEquals(100_000, own.path("discountMinor").asLong());
        assertEquals(pay, own.path("payAtMostMinor").asLong());
        assertEquals("exchange", partner.path("kind").asText());
        assertEquals(1_249_900 + 9_900, partner.path("payAtMostMinor").asLong() + partner.path("saveAtLeastMinor").asLong(), "delivery is in what a partner's card pays too");

        String id = run.path("id").asText();
        s.json(s.post("/runs/" + id + "/choice", Map.of("routeId", own.path("id").asText())), 200);
        JsonNode draft = s.json(s.post("/runs/" + id + "/approval/draft", Map.of("addressId", home)), 201);
        assertEquals(pay, draft.path("amountMinor").asLong());
        String oid = s.json(s.post("/runs/" + id + "/approval", Map.of("proof", Shopper.proof("approve", allowance, draft.path("digest").asText()))), 200).path("id").asText();
        world.approveOnCard(toCardApproval(s, oid));
        orders.carry(oid);
        JsonNode placed = s.json(s.get("/orders/" + oid), 200);
        assertEquals("PLACED", placed.path("state").asText(), placed.toString());
        assertEquals("WEAR500", placed.path("product").path("coupon").path("code").asText());
        assertEquals(9_900, placed.path("product").path("deliveryMinor").asLong());
        JsonNode split = placed.path("split");
        assertEquals(1_259_800, split.path("listMinor").asLong());
        assertEquals(pay, split.path("bMinor").asLong());
        assertEquals("WEAR500", world.checkouts.get("om-co-" + oid).path("request").path("discounts").path("codes").path(0).asText());
    }

    @Test
    void theExchangeIsAskedForTheWholeAmountTheStoreAsks() throws Exception {
        Shopper s = new Shopper();
        String allowance = s.allowance(PER_ORDER, MONTHLY), home = s.address();
        int before = world.intents.size();
        JsonNode run = s.json(s.post("/runs", Map.of("productId", "p12")), 201), route = run.path("routes").path(0);
        assertEquals("exchange", route.path("kind").asText(), run.toString());
        s.json(s.post("/runs/" + run.path("id").asText() + "/choice", Map.of("routeId", route.path("id").asText())), 200);
        JsonNode intent = world.intents.get(before);
        assertEquals(1_259_800, intent.path("listMinor").asLong());
        assertTrue(intent.path("maxPriceMinor").asLong() == route.path("payAtMostMinor").asLong());
        assertEquals("APPROVE", s.json(s.get("/runs/" + run.path("id").asText()), 200).path("state").asText(), "the award is for that amount");

        // the partner's agent is told what to buy and the code its price counts on, with the order
        String at = "/runs/" + run.path("id").asText() + "/approval";
        JsonNode draft = s.json(s.post(at + "/draft", Map.of("addressId", home)), 201);
        String oid = s.json(s.post(at, Map.of("proof", Shopper.proof("approve", allowance, draft.path("digest").asText()))), 200).path("id").asText();
        orders.carry(oid);
        JsonNode sent = world.executions.get(s.json(s.get("/orders/" + oid), 200).path("auctionId").asLong());
        assertEquals("[{\"quantity\":1,\"id\":\"p12\"}]", sent.path("items").toString());
        assertEquals("[\"WEAR500\"]", sent.path("discountCodes").toString());
    }

    /** Asks for p11, takes the own-card route and approves on the phone: the order, HELD. */
    private JsonNode approved(Shopper s, String allowance, String home) throws Exception {
        JsonNode run = s.json(s.post("/runs", Map.of("productId", "p11")), 201);
        String id = run.path("id").asText();
        s.json(s.post("/runs/" + id + "/choice", Map.of("routeId", "own-card-o11")), 200);
        JsonNode draft = s.json(s.post("/runs/" + id + "/approval/draft", Map.of("addressId", home)), 201);
        return s.json(s.post("/runs/" + id + "/approval", Map.of("proof", Shopper.proof("approve", allowance, draft.path("digest").asText()))), 200);
    }

    @Test
    void theShoppersOwnCardBuysAtTheStoreAfterThePhoneAndTheCardApprove() throws Exception {
        Shopper s = new Shopper();
        String allowance = s.allowance(PER_ORDER, MONTHLY);
        String home = s.address();
        String card = hdfcCard(s);
        int intents = world.intents.size();

        JsonNode run = s.json(s.post("/runs", Map.of("productId", "p11")), 201);
        assertEquals("CHOOSE", run.path("state").asText(), run.toString());
        JsonNode own = run.path("routes").path(0);
        assertEquals("own-card", own.path("kind").asText(), "the cheaper way first: no fee, no partner's yield");
        assertEquals("own-card-o11", run.path("recommended").asText());
        assertEquals(card, own.path("card").path("ref").asText());
        assertEquals("0015", own.path("card").path("last4").asText());
        assertEquals(49_990, own.path("discountMinor").asLong());
        assertEquals(0, own.path("feeMinor").asLong());
        assertEquals(PAY, own.path("payAtMostMinor").asLong());
        assertEquals("exchange", run.path("routes").path(1).path("kind").asText(), "the exchange is still offered");
        assertTrue(run.path("steps").findValues("title").stream().anyMatch(t -> t.asText().equals("Checked your cards")));

        String id = run.path("id").asText();
        JsonNode chosen = s.json(s.post("/runs/" + id + "/choice", Map.of("routeId", own.path("id").asText())), 200);
        assertEquals("APPROVE", chosen.path("state").asText(), "no auction for your own card");
        assertEquals(intents, world.intents.size());
        s.post("/runs/" + id + "/approval/draft", Map.of("addressId", home, "cardRef", "card_other")).then().statusCode(422);
        JsonNode draft = s.json(s.post("/runs/" + id + "/approval/draft", Map.of("addressId", home)), 201);
        assertEquals(PAY, draft.path("amountMinor").asLong());
        JsonNode order = s.json(s.post("/runs/" + id + "/approval", Map.of("proof", Shopper.proof("approve", allowance, draft.path("digest").asText()))), 200);
        String oid = order.path("id").asText();
        assertEquals("own-card", order.path("route").asText());
        assertEquals("HELD", order.path("state").asText());
        assertEquals(PAY, world.spent.get(allowance), "the purchase is reserved against the allowance like any other");
        assertTrue(world.cardMandates.isEmpty() && world.checkouts.isEmpty(), "nothing is asked of the card or the store before the phone approves");

        String mdt = toCardApproval(s, oid);
        JsonNode waiting = s.json(s.get("/orders/" + oid), 200);
        assertEquals("CARD_APPROVAL", waiting.path("state").asText(), waiting.toString());
        JsonNode m = world.cardMandates.get(mdt);
        assertEquals("https://agent-psp.difme.local/consent/mandate/" + mdt, waiting.path("cardApproval").path("url").asText());
        assertEquals(World.T0 + 15 * 60_000, waiting.path("cardApproval").path("expiresAtMs").asLong());
        assertEquals("4499.10", m.path("limit").asText(), "a mandate for exactly the approved amount");
        assertEquals(1, m.path("maxPurchases").asInt());
        assertFalse(m.path("autonomous").asBoolean(), "the card's holder approves; the agent never pays on its own");
        assertEquals("DIFME shop", m.path("merchant").asText());
        assertEquals(card, m.path("cardRef").asText());
        assertTrue(m.path("cardholderId").asText().startsWith("om-") && !m.path("cardholderId").asText().contains(s.sub));

        orders.carry(oid);
        assertEquals("CARD_APPROVAL", s.json(s.get("/orders/" + oid), 200).path("state").asText(), "it waits for the card's passkey");
        assertTrue(world.checkouts.isEmpty(), "and the address goes nowhere meanwhile");

        world.approveOnCard(mdt);
        orders.carry(oid);
        JsonNode placed = s.json(s.get("/orders/" + oid), 200);
        assertEquals("PLACED", placed.path("state").asText(), placed.toString());
        assertEquals(1, world.storeOrders.size());
        assertEquals(world.storeOrders.get(0), placed.path("storeOrderId").asText());
        assertTrue(placed.path("cardApproval").isMissingNode());
        assertEquals(PAY, placed.path("split").path("bMinor").asLong());
        assertEquals(49_990, placed.path("split").path("buyerSavesMinor").asLong());
        JsonNode co = world.checkouts.get("om-co-" + oid);
        assertEquals("437551", co.path("request").path("card_offer").path("issuer_bin").asText(), "the store applies its offer for the card's BIN");
        assertEquals("p11", co.path("request").path("line_items").path(0).path("item").path("id").asText());
        assertEquals("560038", co.path("request").path("shipping_address").path("postal_code").asText(), "the address goes to the store at checkout");

        orders.carry(oid);
        assertEquals(1, world.storeOrders.size(), "carried again: nothing more is bought");
        s.get("/orders/" + oid + "/evidence").then().statusCode(404);
        s.post("/orders/" + oid + "/returns", Map.of("fractionBps", 10_000)).then().statusCode(409);
        JsonNode notices = s.json(s.get("/notices"), 200);
        assertTrue(notices.findValues("text").stream().anyMatch(t -> t.asText().contains("card's passkey")), notices.toString());
        assertTrue(notices.findValues("text").stream().anyMatch(t -> t.asText().contains("bought Wireless earbuds with case at DIFME shop")));

        // another shopper can't see it
        Shopper other = new Shopper();
        other.get("/orders/" + oid).then().statusCode(404);
    }

    @Test
    void withoutACardOfTheOffersBankTheAgentSuggestsAddingOne() throws Exception {
        Shopper s = new Shopper();
        s.allowance(PER_ORDER, MONTHLY);
        JsonNode run = s.json(s.post("/runs", Map.of("productId", "p11")), 201);
        assertEquals(1, run.path("routes").size());
        assertEquals("exchange", run.path("routes").path(0).path("kind").asText());
        JsonNode hint = run.path("steps").findParents("title").stream().filter(t -> t.path("title").asText().equals("Checked your cards")).findFirst().orElseThrow();
        assertFalse(hint.path("ok").asBoolean());
        assertTrue(hint.path("detail").asText().startsWith("Add a HDFC Bank card"), hint.toString());
        // a store that doesn't sell through UCP: no own-card route, and no hint either
        hdfcCard(s);
        JsonNode flipkart = s.json(s.post("/runs", Map.of("productId", "p1")), 201);
        assertTrue(flipkart.path("routes").findValues("kind").stream().noneMatch(k -> k.asText().equals("own-card")));
    }

    @Test
    void aPriceChangeAtTheStoreStopsThePurchaseAndGivesTheAllowanceBack() throws Exception {
        Shopper s = new Shopper();
        String allowance = s.allowance(PER_ORDER, MONTHLY);
        String home = s.address();
        hdfcCard(s);
        String oid = approved(s, allowance, home).path("id").asText();
        String mdt = toCardApproval(s, oid);
        world.approveOnCard(mdt);
        world.storePriceChange = 100;
        orders.carry(oid);
        JsonNode failed = s.json(s.get("/orders/" + oid), 200);
        assertEquals("FAILED", failed.path("state").asText());
        assertTrue(failed.path("events").findValues("note").getLast().asText().contains("not the ₹4,499.10 you approved"), failed.toString());
        assertTrue(world.completes.isEmpty(), "nothing was paid");
        assertEquals("CANCELLED", world.cardMandates.get(mdt).path("status").asText());
        assertTrue(world.releases.contains(oid + ":payment_failed"));
    }

    @Test
    void theCardsApprovalMustComeInTime() throws Exception {
        Shopper s = new Shopper();
        String allowance = s.allowance(PER_ORDER, MONTHLY);
        String home = s.address();
        hdfcCard(s);
        String oid = approved(s, allowance, home).path("id").asText();
        String mdt = toCardApproval(s, oid);
        world.now.addAndGet(15 * 60_000 + 1);
        orders.carry(oid);
        JsonNode failed = s.json(s.get("/orders/" + oid), 200);
        assertEquals("FAILED", failed.path("state").asText());
        assertNull(failed.get("cardApproval"));
        assertEquals("CANCELLED", world.cardMandates.get(mdt).path("status").asText());
        assertTrue(world.releases.contains(oid + ":payment_failed"));
        assertTrue(world.checkouts.isEmpty());
    }

    @Test
    void whenThePspAsksForThePurchaseItselfTheShopperApprovesAgain() throws Exception {
        Shopper s = new Shopper();
        String allowance = s.allowance(PER_ORDER, MONTHLY);
        String home = s.address();
        hdfcCard(s);
        String oid = approved(s, allowance, home).path("id").asText();
        String mdt = toCardApproval(s, oid);
        world.approveOnCard(mdt);
        world.pspAsksPurchaseApproval = true;
        orders.carry(oid);
        JsonNode again = s.json(s.get("/orders/" + oid), 200);
        assertEquals("CARD_APPROVAL", again.path("state").asText(), again.toString());
        String url = again.path("cardApproval").path("url").asText();
        assertTrue(url.startsWith("https://agent-psp.difme.local/consent/purchase/"), url);
        orders.carry(oid);
        assertEquals("CARD_APPROVAL", s.json(s.get("/orders/" + oid), 200).path("state").asText());
        world.approveOnCard(url.substring(url.lastIndexOf('/') + 1));
        orders.carry(oid);
        assertEquals("PLACED", s.json(s.get("/orders/" + oid), 200).path("state").asText());
        assertEquals(1, world.storeOrders.size());
    }

    @Test
    void aDeclinedCardFailsTheOrderAndAnUnreachableStoreIsAskedAgain() throws Exception {
        Shopper s = new Shopper();
        String allowance = s.allowance(PER_ORDER, MONTHLY);
        String home = s.address();
        hdfcCard(s);
        String oid = approved(s, allowance, home).path("id").asText();
        String mdt = toCardApproval(s, oid);
        world.approveOnCard(mdt);
        world.storeDown = true;
        orders.carry(oid);
        assertEquals("BUYING", s.json(s.get("/orders/" + oid), 200).path("state").asText(), "a store it can't reach is asked again");
        world.storeDown = false;
        world.storeDeclines = true;
        orders.carry(oid);
        JsonNode failed = s.json(s.get("/orders/" + oid), 200);
        assertEquals("FAILED", failed.path("state").asText());
        assertTrue(failed.path("events").findValues("note").getLast().asText().contains("declined"), failed.toString());
        assertTrue(world.releases.contains(oid + ":payment_failed"));

        // the next purchase is a new one: its own phone approval, its own card mandate
        world.storeDeclines = false;
        JsonNode second = approved(s, allowance, home);
        assertEquals("HELD", second.path("state").asText());
        assertFalse(toCardApproval(s, second.path("id").asText()).equals(mdt), "a mandate of its own");
    }

    // ---- a store without an agent protocol: the agent's browser on its card form (ADR-042, decision 16, route 2) ----

    /** DIFME shop without its UCP endpoint: only its checkout page is left. */
    private void cardFormStore() throws Exception {
        if (sample == null) sample = Jose.JSON.valueToTree(catalogue.get());
        var c = (com.fasterxml.jackson.databind.node.ObjectNode) sample.deepCopy();
        c.remove("sample");
        for (JsonNode st : c.path("stores")) if (st.has("ucp")) {
            var o = (com.fasterxml.jackson.databind.node.ObjectNode) st;
            o.remove("ucp");
            o.putObject("cardForm").put("cart", "http://shop.merchant.svc:8080/checkout?item={product}&coupon={coupon}&bin={bin}").put("total", "#total").put("pay", "#pay")
                    .put("done", "#order").put("failed", "#failed").put("bank", "#bank").put("merchantId", "HYPERSWITCH");
        }
        catalogue.replace(c.toString());
    }

    /** Both approvals given and the browser asked to pay: the order's id. */
    private String paying(Shopper s) throws Exception {
        cardFormStore();
        String allowance = s.allowance(PER_ORDER, MONTHLY), home = s.address();
        hdfcCard(s);
        String oid = approved(s, allowance, home).path("id").asText();
        world.approveOnCard(toCardApproval(s, oid));
        orders.carry(oid);
        assertEquals("BUYING", order(s, oid).path("state").asText());
        return oid;
    }

    private static JsonNode order(Shopper s, String oid) throws Exception {
        return s.json(s.get("/orders/" + oid), 200);
    }

    private void ends(String oid, String status, String storeOrderId) {
        world.browserOutcomes.put(oid, Jose.JSON.createObjectNode().put("status", status).put("storeOrderId", storeOrderId));
        orders.carry(oid);
    }

    @AfterEach
    void sampleCatalogue() {
        if (sample != null) catalogue.replace(sample.toString());
    }

    @Test
    void theAgentsBrowserBuysAtAStoreWithoutAnAgentProtocol() throws Exception {
        Shopper s = new Shopper();
        String oid = paying(s);
        JsonNode job = world.browserJobs.get(oid);
        assertEquals(PAY, job.path("totalMinor").asLong(), "it pays exactly what was approved, or nothing");
        assertEquals("p11", job.path("product").asText());
        assertEquals("437551", job.path("bin").asText());
        assertEquals("#pay", job.path("recipe").path("pay").asText());
        assertEquals("4895370000000001", job.path("card").path("number").asText(), "the network token, never the card's number");
        assertEquals("123", job.path("card").path("code").asText());
        assertFalse(job.toString().contains("TAVV"));
        assertTrue(world.checkouts.isEmpty());
        for (JsonNode st : s.json(s.get("/catalog"), 200).path("stores")) {
            assertFalse(st.has("cardForm"), "the operator's selectors aren't the shopper's business");
            if ("difme-shop".equals(st.path("id").asText())) assertTrue(st.path("agentPays").asBoolean());
        }

        ends(oid, "running", null);
        assertEquals("BUYING", order(s, oid).path("state").asText());
        ends(oid, "placed", "OD-77");
        JsonNode placed = order(s, oid);
        assertEquals("PLACED", placed.path("state").asText(), placed.toString());
        assertEquals("OD-77", placed.path("storeOrderId").asText());
        assertTrue(world.confirmed.containsValue("APPROVED"));
    }

    @Test
    void whenTheBrowserCannotSayTheCardNetworkDoesAndNothingIsPaidTwice() throws Exception {
        Shopper s = new Shopper();
        String oid = paying(s);
        orders.carry(oid);                                      // the browser restarted: it knows no such job
        assertEquals("BUYING", order(s, oid).path("state").asText(), "not failed while the network may still report a charge");
        world.networkCharged.add(world.holdCredentials.get("om-pay-" + oid).path("credentialRef").asText());
        orders.carry(oid);
        JsonNode placed = order(s, oid);
        assertEquals("PLACED", placed.path("state").asText());
        assertFalse(placed.has("storeOrderId"));
        assertTrue(placed.path("events").toString().contains("no order number"), placed.toString());
        assertEquals(1, world.browserJobs.size());
    }

    @Test
    void aPaymentNobodyMadeEndsAndGivesTheMoneyBack() throws Exception {
        Shopper s = new Shopper();
        world.browserDown = true;                               // the answer to the start was lost
        String oid = paying(s);
        orders.carry(oid);
        assertEquals("BUYING", order(s, oid).path("state").asText());
        world.now.addAndGet(11 * 60_000);
        orders.carry(oid);
        assertEquals("FAILED", order(s, oid).path("state").asText());
        assertTrue(world.confirmed.containsValue("CANCELLED"));
        assertEquals(1, world.browserJobs.size());
    }

    @Test
    void aPriceTheBankOrTheCardThatSaysNoBuysNothing() throws Exception {
        for (var e : Map.of("refused", "you approved", "declined", "declined", "challenge", "in person").entrySet()) {
            reset();
            Shopper s = new Shopper();
            String oid = paying(s);
            ends(oid, e.getKey(), null);
            JsonNode o = order(s, oid);
            assertEquals("FAILED", o.path("state").asText(), e.getKey());
            assertTrue(o.path("events").toString().contains(e.getValue()), o.toString());
        }
    }

    @Test
    void whatOnlyThePersonCanDoIsLeftToThem() throws Exception {
        for (String[] e : new String[][] {{"refused", "sign-in", "signed-in customers only"}, {"refused", "one-time-code", "one-time code first"}, {"challenge", "one-time-code", "never reads or enters"}}) {
            reset();
            Shopper s = new Shopper();
            String oid = paying(s);
            world.browserOutcomes.put(oid, Jose.JSON.createObjectNode().put("status", e[0]).put("needs", e[1]));
            orders.carry(oid);
            JsonNode o = order(s, oid);
            assertEquals("FAILED", o.path("state").asText());
            assertTrue(o.path("events").toString().contains(e[2]), o.toString());
            assertEquals("sign-in".equals(e[1]) ? "SIGN_IN" : "ONE_TIME_CODE", o.path("needsYou").asText());
            assertTrue(o.path("browserCheckout").asBoolean() && o.path("events").toString().contains("no connection for agents"), o.toString());
        }
    }

    @Test
    void theOperatorsCardFormIsChecked() {
        for (String cart : new String[] {"https://{product}.example/x", "ftp://a.example/{product}", "https://a.example/cart", "https://u@a.example/{product}"}) {
            var c = Jose.JSON.createObjectNode();
            c.putArray("offers");
            c.putArray("products");
            var st = c.putArray("stores").addObject().put("id", "a-store").put("name", "A store");
            st.putArray("hosts").add("a.example");
            st.putObject("cardForm").put("cart", cart).put("total", "#t").put("pay", "#p").put("done", "#d").put("failed", "#f");
            assertEquals(422, org.junit.jupiter.api.Assertions.assertThrows(dev.difme.offermate.agent.Problem.class, () -> catalogue.replace(c.toString())).status, cart);
            ((com.fasterxml.jackson.databind.node.ObjectNode) st.at("/cardForm")).put("cart", "https://a.example/{product}?c={click}").put("codeField", "#c");
            assertEquals(422, org.junit.jupiter.api.Assertions.assertThrows(dev.difme.offermate.agent.Problem.class, () -> catalogue.replace(c.toString())).status, "a code field without its button");
        }
    }
}
