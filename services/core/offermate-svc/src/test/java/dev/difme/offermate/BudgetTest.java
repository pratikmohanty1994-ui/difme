package dev.difme.offermate;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.offermate.agent.Allowances;
import dev.difme.offermate.agent.Catalogue;
import dev.difme.offermate.agent.Model;
import dev.difme.offermate.agent.Orders;
import dev.difme.offermate.agent.Runs;
import dev.difme.offermate.jose.Jose;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Buying inside a budget (human not present): the shopper approves the budget once, with the phone's key and the
 * card's passkey; the agent then finds, chooses and buys with nobody looking. What the budget does not cover waits.
 */
@QuarkusTest
class BudgetTest {
    static final long PER_ORDER = 10_000_000, MONTHLY = 20_000_000;

    @Inject World world;
    @Inject Orders orders;
    @Inject Runs runs;
    @Inject Catalogue catalogue;

    @BeforeEach
    void reset() {
        world.reset();
        orders.kicker(id -> {});
    }

    private record Set(Shopper s, String allowance, String home, String card, String cardMandate) {}

    private Set budget(long perOrder, long minSave, boolean cardApproves) throws Exception {
        return budget(perOrder, minSave, cardApproves, Map.of());
    }

    private Set budget(long perOrder, long minSave, boolean cardApproves, Map<String, Object> rules) throws Exception {
        Shopper s = new Shopper();
        String home = s.address();
        String url = s.json(s.post("/cards/enrolments", null), 201).path("consentUrl").asText();
        world.finishEnrolment(url.substring(url.lastIndexOf('/') + 1), "437551", "0015", "Visa");
        String card = s.json(s.get("/cards"), 200).get(0).path("ref").asText();
        String id = s.budget(perOrder, MONTHLY, home, card, minSave, rules);
        JsonNode b = allowance(s).path("budget");
        assertEquals("WAITING", b.path("cardStatus").asText(), b.toString());
        String page = b.path("approvalUrl").asText();
        String mdt = page.substring(page.lastIndexOf('/') + 1);
        if (cardApproves) {
            world.approveOnCard(mdt);
            assertEquals("ACTIVE", allowance(s).path("budget").path("cardStatus").asText());
        }
        return new Set(s, id, home, card, mdt);
    }

    private static JsonNode allowance(Shopper s) throws Exception {
        return s.json(s.get("/allowance"), 200).path("allowance");
    }

    private static JsonNode ask(Shopper s, String product) throws Exception {
        return s.json(s.post("/runs", Map.of("productId", product)), 201);
    }

    /** Asks inside the budget and leaves the agent to it: it holds back while the shopper could step in, then goes on. */
    private JsonNode asked(Set b, String product) throws Exception {
        JsonNode run = ask(b.s, product);
        assertEquals("CHOOSE", run.path("state").asText(), run.toString());
        assertEquals(world.now.get() + 15_000, run.path("goesAtMs").asLong());
        world.now.addAndGet(14_000);
        runs.carry(b.s.sub, run.path("id").asText());
        assertEquals("CHOOSE", s(b, "/runs/" + run.path("id").asText()).path("state").asText(), "still the shopper's to stop");
        world.now.addAndGet(1_001);
        JsonNode on = s(b, "/runs/" + run.path("id").asText());
        assertFalse(on.has("goesAtMs"), on.toString());
        return on;
    }

    private static boolean told(Shopper s, String text) throws Exception {
        return s.json(s.get("/notices"), 200).findValues("text").stream().anyMatch(t -> t.asText().contains(text));
    }

    @Test
    void theAgentBuysOnTheExchangeWhileNobodyIsLooking() throws Exception {
        Set b = budget(PER_ORDER, 100_000, true);
        world.auctionOpen = true;
        JsonNode run = asked(b, "p1");
        String id = run.path("id").asText();
        assertEquals("AUCTION", run.path("state").asText(), "asked once; the agent took the way it found: " + run);
        runs.carry(b.s.sub, id);
        assertFalse(world.spent.containsKey(b.allowance), "an open auction buys nothing");

        world.auctionOpen = false;
        runs.carry(b.s.sub, id);                                // the worker's pass: no request from the shopper
        JsonNode done = s(b, "/runs/" + id);
        assertEquals("DONE", done.path("state").asText(), done.toString());
        String oid = done.path("orderId").asText();
        assertEquals(6_749_903L, world.spent.get(b.allowance), "reserved against the budget at the mandate service");
        orders.carry(oid);
        JsonNode order = s(b, "/orders/" + oid);
        assertEquals("PLACED", order.path("state").asText(), order.toString());
        assertEquals("Bengaluru", order.path("deliverTo").path("city").asText());
        assertTrue(told(b.s, "inside your budget"));

        // the money is held on the card its holder approved the budget with, for this purchase's amount
        ObjectNode held = world.holdCredentials.get(oid);
        assertEquals(b.cardMandate, held.path("mandateId").asText());
        assertEquals(6_749_903L, held.path("amountMinor").asLong());
        JsonNode sent = world.executions.values().iterator().next().path("buyerCard");
        assertEquals(held.path("cryptogram").asText(), sent.path("cryptogram").asText());
        assertEquals("APPROVED", world.confirmed.get(held.path("credentialRef").asText()));

        runs.carry(b.s.sub, id);
        assertEquals(1, s(b, "/orders").size(), "carried again: nothing more is bought");
        assertEquals(6_749_903L, world.spent.get(b.allowance));
    }

    /** An order on the exchange, inside the budget, reserved and waiting for the worker to buy it. */
    private String exchangeOrder(Set b) throws Exception {
        JsonNode run = asked(b, "p1");
        runs.carry(b.s.sub, run.path("id").asText());
        return s(b, "/runs/" + run.path("id").asText()).path("orderId").asText();
    }

    @Test
    void aPurchaseNobodyCouldMakeGivesTheCardsBudgetBack() throws Exception {
        Set b = budget(PER_ORDER, 100_000, true);
        String oid = exchangeOrder(b);
        world.fulfilled = false;
        orders.carry(oid);
        assertEquals("FAILED", s(b, "/orders/" + oid).path("state").asText());
        assertEquals("CANCELLED", world.confirmed.get(world.holdCredentials.get(oid).path("credentialRef").asText()));
        assertEquals("ACTIVE", world.cardMandates.get(b.cardMandate).path("status").asText());
    }

    @Inject dev.difme.offermate.store.Store store;

    /** A partner, verified, at this node of the exchange. */
    private Shopper partner(int node) throws Exception {
        Shopper p = new Shopper();
        String kyc = p.json(p.post("/partner/kyc", null), 201).path("requestId").asText();
        world.walletAnswers(kyc, "digest-" + java.util.UUID.randomUUID().toString().substring(0, 20), true);
        p.json(p.get("/partner/kyc/" + kyc), 200);
        store.setNodeRef(p.sub, node);
        return p;
    }

    private static JsonNode only(Shopper p) throws Exception {
        JsonNode open = p.json(p.get("/partner/purchases"), 200);
        assertEquals(1, open.size(), open.toString());
        return open.get(0);
    }

    /** The store has no agent protocol and its checkout asks for the cardholder (ADR-042 decision 16, routes 3 and 4). */
    @Test
    void aPartnerBuysOnTheirOwnPhoneAndTheNextOneIfTheyDoNot() throws Exception {
        JsonNode sample = Jose.JSON.readTree(given().header("X-Difme-Operator", "ops-1").get("/v1/operator/offermate/catalog").then().statusCode(200).extract().asString());
        ObjectNode phone = sample.deepCopy();
        phone.path("stores").forEach(st -> { if (!st.has("ucp")) ((ObjectNode) st).put("phoneCheckout", true); });
        put(phone);
        Shopper first = partner(7), second = partner(3), stranger = new Shopper();
        try {
            // nobody answers 7's call; 3 starts it, sees where it goes, and buys it
            Set b = budget(PER_ORDER, 100_000, true);
            String oid = exchangeOrder(b);
            orders.carry(oid);
            assertEquals("BUYING", s(b, "/orders/" + oid).path("state").asText());
            JsonNode t = only(first);
            assertEquals("WAITING", t.path("state").asText());
            assertEquals(6_500_000, t.path("amountMinor").asLong());
            assertFalse(t.has("address"), "nobody sees the address before they start: " + t);
            assertTrue(told(first, "You won an order"));
            assertEquals(0, second.json(second.get("/partner/purchases"), 200).size(), "one partner at a time");
            assertFalse(store.dueOrders(world.now.get(), 1_000).contains(oid), "left alone while the partner has time");
            String id7 = t.path("id").asText();
            stranger.post("/partner/purchases/" + id7 + "/start", null).then().statusCode(404);
            first.post("/partner/purchases/" + id7 + "/placed", Map.of("storeOrderId", "OD-1")).then().statusCode(409);     // not started

            world.now.addAndGet(30 * 60_000 + 1);
            assertTrue(store.dueOrders(world.now.get(), 1_000).contains(oid));
            first.post("/partner/purchases/" + id7 + "/start", null).then().statusCode(409);
            world.exchangeDown = true;
            orders.carry(oid);                                       // the exchange can't be told yet: nobody else is asked
            assertEquals(0, second.json(second.get("/partner/purchases"), 200).size());
            world.exchangeDown = false;
            orders.carry(oid);
            assertEquals("68", world.inPerson.values().iterator().next().get(7));
            assertTrue(told(first, "Don't order it now"));
            String id3 = only(second).path("id").asText();
            JsonNode mine = second.json(second.post("/partner/purchases/" + id3 + "/start", null), 200);
            assertEquals("STARTED", mine.path("state").asText());
            assertEquals("12 MG Road, Indiranagar", mine.path("address").path("line").asText());
            assertEquals(mine, second.json(second.post("/partner/purchases/" + id3 + "/start", null), 200), "started once");
            second.post("/partner/purchases/" + id3 + "/placed", Map.of("storeOrderId", "a b")).then().statusCode(422);
            assertEquals(0, second.json(second.post("/partner/purchases/" + id3 + "/placed", Map.of("storeOrderId", "OD-77")), 200).size());
            second.post("/partner/purchases/" + id3 + "/decline", Map.of("reason", "CARD")).then().statusCode(409);
            orders.carry(oid);
            JsonNode order = s(b, "/orders/" + oid);
            assertEquals("PLACED", order.path("state").asText(), order.toString());
            assertEquals(3, order.path("boughtBy").asInt());

            // both pass: the hold is released and the budget has its amount back
            world.reset();
            Set c = budget(PER_ORDER, 100_000, true);
            String none = exchangeOrder(c);
            orders.carry(none);
            first.post("/partner/purchases/" + only(first).path("id").asText() + "/decline", Map.of("reason", "MAYBE")).then().statusCode(422);
            first.json(first.post("/partner/purchases/" + only(first).path("id").asText() + "/decline", Map.of("reason", "CARD")), 200);
            orders.carry(none);
            second.json(second.post("/partner/purchases/" + only(second).path("id").asText() + "/decline", Map.of("reason", "STORE")), 200);
            orders.carry(none);
            assertEquals(Map.of(7, "05", 3, "91"), world.inPerson.values().iterator().next());
            assertEquals("FAILED", s(c, "/orders/" + none).path("state").asText());
            assertEquals("CANCELLED", world.confirmed.get(world.holdCredentials.get(none).path("credentialRef").asText()));
        } finally {
            put(sample);
            store.setNodeRef(first.sub, 9_007);                      // other tests' partners 7 and 3 are nobody's phone
            store.setNodeRef(second.sub, 9_003);
        }
    }

    /** Outside the budget: the shopper approves the deal on their phone, and the hold of it with their card's passkey. */
    private String approvedByTheShopper(Set b) throws Exception {
        JsonNode run = ask(b.s, "p1");
        String id = run.path("id").asText();
        if ("CHOOSE".equals(run.path("state").asText()))
            b.s.json(b.s.post("/runs/" + id + "/choice", Map.of("routeId", run.path("recommended").asText())), 200);
        assertEquals("APPROVE", s(b, "/runs/" + id).path("state").asText());
        JsonNode draft = b.s.json(b.s.post("/runs/" + id + "/approval/draft", Map.of("addressId", b.home, "cardRef", b.card)), 201);
        String oid = b.s.json(b.s.post("/runs/" + id + "/approval", Map.of("proof", Shopper.proof("approve", b.allowance, draft.path("digest").asText()))), 200)
                .path("id").asText();
        orders.carry(oid);
        return oid;
    }

    private static String page(JsonNode order) {
        String url = order.path("cardApproval").path("url").asText();
        return url.substring(url.lastIndexOf('/') + 1);
    }

    @Test
    void aPurchaseTheShopperApprovesIsHeldOnTheirCardOnceItsPasskeyAgrees() throws Exception {
        Set b = budget(PER_ORDER, 100_000, false);
        String oid = approvedByTheShopper(b);
        JsonNode order = s(b, "/orders/" + oid);
        assertEquals("CARD_APPROVAL", order.path("state").asText(), order.toString());
        String mdt = page(order);
        JsonNode m = world.cardMandates.get(mdt);
        assertEquals("DIFME marketplace", m.path("merchant").asText(), "only for the hold");
        assertEquals("67499.03", m.path("limit").asText(), "exactly the approved amount");
        assertEquals(1, m.path("maxPurchases").asInt());
        assertFalse(m.path("autonomous").asBoolean());
        assertEquals(b.card, m.path("cardRef").asText());
        orders.carry(oid);
        assertTrue(world.executions.isEmpty(), "nothing is bought, and no address leaves, before the card agrees");

        world.approveOnCard(mdt);
        orders.carry(oid);
        assertEquals("PLACED", s(b, "/orders/" + oid).path("state").asText());
        ObjectNode held = world.holdCredentials.get(oid);
        assertEquals(mdt, held.path("mandateId").asText());
        assertEquals(held.path("cryptogram").asText(), world.executions.values().iterator().next().path("buyerCard").path("cryptogram").asText());
        assertEquals("APPROVED", world.confirmed.get(held.path("credentialRef").asText()));
    }

    @Test
    void aHoldTheCardNeverApprovesOrNobodyCouldUseEndsItsMandate() throws Exception {
        Set b = budget(PER_ORDER, 100_000, false);
        String oid = approvedByTheShopper(b), mdt = page(s(b, "/orders/" + oid));
        world.approveOnCard(mdt);
        world.fulfilled = false;
        orders.carry(oid);
        assertEquals("FAILED", s(b, "/orders/" + oid).path("state").asText());
        assertEquals(400, s(b, "/orders/" + oid).path("compensationMinor").asLong(), "paid out of the partners' deposits");
        assertEquals("CANCELLED", world.confirmed.get(world.holdCredentials.get(oid).path("credentialRef").asText()));
        assertEquals("CANCELLED", world.cardMandates.get(mdt).path("status").asText());
        assertTrue(world.releases.contains(oid + ":payment_failed"), "and the allowance has its amount back");
        world.fulfilled = true;
        int bought = world.executions.size();

        String late = approvedByTheShopper(b), unapproved = page(s(b, "/orders/" + late));
        world.now.addAndGet(16 * 60_000);
        orders.carry(late);
        assertEquals("FAILED", s(b, "/orders/" + late).path("state").asText());
        assertEquals("CANCELLED", world.cardMandates.get(unapproved).path("status").asText());
        assertEquals(bought, world.executions.size());
    }

    @Test
    void theHoldWaitsForTheCardWhenItsPaymentServiceAsksAgain() throws Exception {
        Set b = budget(PER_ORDER, 100_000, true);
        String oid = exchangeOrder(b);
        world.pspDown = true;
        orders.carry(oid);
        assertEquals("BUYING", s(b, "/orders/" + oid).path("state").asText(), "asked again later");
        assertTrue(world.executions.isEmpty(), "nothing is bought before the hold can be placed");
        world.pspDown = false;
        world.pspAsksPurchaseApproval = true;
        orders.carry(oid);
        JsonNode order = s(b, "/orders/" + oid);
        assertEquals("CARD_APPROVAL", order.path("state").asText(), order.toString());
        orders.carry(oid);
        assertTrue(world.executions.isEmpty(), "it waits for the card's passkey");
        String url = order.path("cardApproval").path("url").asText();
        world.purchaseApprovals.put(url.substring(url.lastIndexOf('/') + 1), "APPROVED");
        orders.carry(oid);
        assertEquals("PLACED", s(b, "/orders/" + oid).path("state").asText());
        assertEquals(1, world.executions.size());
    }

    @Test
    void theShopperCanStopItBeforeTheAgentBuys() throws Exception {
        Set b = budget(PER_ORDER, 10_000, true);
        String id = ask(b.s, "p11").path("id").asText();
        JsonNode stopped = b.s.json(b.s.post("/runs/" + id + "/stop", "{}"), 200);
        assertTrue("NO_DEAL".equals(stopped.path("state").asText()) && !stopped.has("goesAtMs"), stopped.toString());
        world.now.addAndGet(60_000);
        runs.carry(b.s.sub, id);
        assertEquals("NO_DEAL", s(b, "/runs/" + id).path("state").asText());
        assertTrue(!world.spent.containsKey(b.allowance) && world.storeOrders.isEmpty() && s(b, "/orders").isEmpty());
    }

    @Test
    void theShoppersPickIsBoughtAtOnceOnlyWhenTheBudgetCoversIt() throws Exception {
        Set b = budget(PER_ORDER, 10_000, true);
        JsonNode run = ask(b.s, "p11");
        String id = run.path("id").asText();
        b.s.json(b.s.post("/runs/" + id + "/choice", Map.of("routeId", run.path("recommended").asText())), 200);
        assertEquals("DONE", s(b, "/runs/" + id).path("state").asText(), "picked: nothing left to hold back for");

        // the exchange's way saves less than the budget asks for, so the shopper's pick of it is theirs to approve
        Set c = budget(PER_ORDER, 45_000, true);
        run = ask(c.s, "p11");
        assertEquals("own-card", route(run, run.path("recommended").asText()).path("kind").asText(), run.toString());
        JsonNode other = null;
        for (JsonNode t : run.path("routes")) if ("exchange".equals(t.path("kind").asText())) other = t;
        assertTrue(other != null && other.path("saveAtLeastMinor").asLong() < 45_000, run.toString());
        id = run.path("id").asText();
        c.s.json(c.s.post("/runs/" + id + "/choice", Map.of("routeId", other.path("id").asText())), 200);
        world.now.addAndGet(60_000);
        runs.carry(c.s.sub, id);
        assertEquals("APPROVE", s(c, "/runs/" + id).path("state").asText());
        runs.carry(c.s.sub, id);
        assertEquals("APPROVE", s(c, "/runs/" + id).path("state").asText(), "it waits for the shopper");
        assertFalse(world.spent.containsKey(c.allowance));
    }

    private static JsonNode route(JsonNode run, String id) {
        for (JsonNode t : run.path("routes")) if (id.equals(t.path("id").asText())) return t;
        throw new AssertionError("no route " + id + " in " + run);
    }

    @Test
    void theAgentPaysWithTheBudgetsCardAsOftenAsTheBudgetAllows() throws Exception {
        Set b = budget(PER_ORDER, 10_000, true);
        JsonNode mandate = world.cardMandates.get(b.cardMandate);
        assertTrue(mandate.path("autonomous").asBoolean());
        assertEquals("600000.00", mandate.path("limit").asText(), "three months of the monthly limit");
        assertTrue(mandate.path("merchants").toString().contains("DIFME shop"));
        for (int i = 1; i <= 2; i++) {
            JsonNode run = asked(b, "p11");
            assertEquals("DONE", run.path("state").asText(), "no auction, so it is bought at once: " + run);
            orders.carry(run.path("orderId").asText());
            JsonNode order = s(b, "/orders/" + run.path("orderId").asText());
            assertEquals("PLACED", order.path("state").asText(), order.toString());
            assertEquals("own-card", order.path("route").asText());
            assertEquals(i, world.storeOrders.size());
        }
        assertEquals(1, world.cardMandates.size(), "one card mandate, approved once");
    }

    @Test
    void anOrderThatFailsLeavesTheBudgetsCardMandateStanding() throws Exception {
        Set b = budget(PER_ORDER, 10_000, true);
        String oid = asked(b, "p11").path("orderId").asText();
        b.s.delete("/addresses/" + b.home).then().statusCode(204);
        orders.carry(oid);
        assertEquals("FAILED", s(b, "/orders/" + oid).path("state").asText());
        assertEquals("ACTIVE", world.cardMandates.get(b.cardMandate).path("status").asText());
        // the budget named that address: the next purchase waits, and only the shopper can send it elsewhere
        JsonNode run = asked(b, "p11");
        assertEquals("APPROVE", run.path("state").asText(), run.toString());
        assertTrue(told(b.s, "needs you"));
        String id = run.path("id").asText(), office = b.s.address();
        JsonNode draft = b.s.json(b.s.post("/runs/" + id + "/approval/draft", Map.of("addressId", office)), 201);
        b.s.post("/runs/" + id + "/approval", "{}").then().statusCode(422);
        b.s.json(b.s.post("/runs/" + id + "/approval", Map.of("proof", Shopper.proof("approve", b.allowance, draft.path("digest").asText()))), 200);
    }

    @Test
    void nothingIsBoughtBeforeTheCardApprovesOrBelowTheLeastSaving() throws Exception {
        Set waiting = budget(PER_ORDER, 10_000, false);
        assertEquals("CHOOSE", ask(waiting.s, "p11").path("state").asText());
        Set picky = budget(PER_ORDER, 60_000, true);            // p11 saves ₹499.90, less than ₹600
        JsonNode run = ask(picky.s, "p11");
        assertEquals("CHOOSE", run.path("state").asText());
        assertTrue(run.toString().contains("Needs your choice") && !run.has("goesAtMs"));
        runs.carry(picky.s.sub, run.path("id").asText());
        assertEquals("CHOOSE", s(picky, "/runs/" + run.path("id").asText()).path("state").asText());
        assertTrue(!world.spent.containsKey(picky.allowance) && !world.spent.containsKey(waiting.allowance) && world.storeOrders.isEmpty());
        Set small = budget(50_000, 10_000, true);
        assertEquals("NEEDS_ALLOWANCE", ask(small.s, "p11").path("state").asText(), "over the budget's most per order");
    }

    /** p11 is sold at a store with its own-card checkout; the budget's other limits are signed, told to the card and kept. */
    @Test
    void theAgentKeepsToTheStoresTheGoodsAndHowOften() throws Exception {
        Model.Product p = catalogue.get().products().stream().filter(x -> x.id().equals("p11")).findFirst().orElseThrow();
        String word = p.name().split(" ")[0];
        Set b = budget(PER_ORDER, 10_000, true, Map.of("stores", List.of(p.store()), "categories", List.of(p.category()), "goods", List.of(word),
                "minOrderMinor", 100_000, "often", Map.of("every", "MONTH", "purchases", 1)));
        JsonNode pc = world.openMandates.get(b.allowance).path("policy_constraints");
        assertEquals(p.store(), pc.path("allowed_merchants").path(0).asText());
        assertEquals(p.category(), pc.path("allowed_goods_categories").path(0).asText());
        assertEquals("{\"every\":\"MONTH\",\"purchases\":1}", pc.path("recurrence").toString());
        assertEquals(1, pc.path("max_quantity").asInt());
        ObjectNode card = world.cardMandates.get(b.cardMandate);
        assertEquals(2, card.path("merchants").size(), "the exchange's hold and the one store: " + card);
        assertEquals("MONTH", card.path("recurrence").path("every").asText());
        assertEquals(p.category(), card.path("merchantCategory").asText());
        assertEquals(1, card.path("quantity").asInt());
        assertEquals(p.store(), allowance(b.s).path("budget").path("rules").path("stores").path(0).asText());

        assertTrue(asked(b, "p11").has("orderId"), "inside every limit the agent buys it");
        JsonNode action = world.closedMandates.get(world.closedMandates.size() - 1).path("action");
        assertEquals(p.store(), action.path("merchant").asText());
        assertEquals(p.name(), action.path("title").asText());
        JsonNode again = ask(b.s, "p11");
        assertTrue(!again.has("goesAtMs") && again.toString().contains("allows a purchase once a month"), again.toString());

        String other = catalogue.get().stores().stream().map(Model.Store::id).filter(x -> !x.equals(p.store())).findFirst().orElseThrow();
        for (Map.Entry<Map<String, Object>, String> c : Map.<Map<String, Object>, String>of(Map.of("stores", List.of(other)), "other stores",
                Map.of("goods", List.of("submarine")), "is for submarine", Map.of("minOrderMinor", 600_000), "costs less than",
                Map.of("startsAtMs", world.now.get() + 86_400_000L), "hasn't started").entrySet()) {
            Set o = budget(PER_ORDER, 10_000, true, c.getKey());
            JsonNode run = ask(o.s, "p11");
            assertTrue(!run.has("goesAtMs") && run.toString().contains(c.getValue()), c + ": " + run);
        }
        Shopper s = b.s;
        s.post("/allowance/" + b.allowance + "/revoke", Map.of("proof", Shopper.proof("revoke", b.allowance, null))).then().statusCode(200);
        for (Map<String, Object> bad : List.<Map<String, Object>>of(Map.of("stores", List.of("nowhere")), Map.of("categories", List.of("Boats")), Map.of("goods", List.of("--")),
                Map.of("minOrderMinor", PER_ORDER + 1), Map.of("minRatingTenths", 51), Map.of("often", Map.of("every", "YEAR", "purchases", 1)),
                Map.of("startsAtMs", world.now.get() + 91 * 86_400_000L)))
            assertEquals(422, s.post("/allowance/drafts", Map.of("perOrderMaxMinor", PER_ORDER, "monthlyMaxMinor", MONTHLY, "validDays", 90, "holder", s.holder(),
                    "budget", Map.of("addressId", b.home, "cardRef", b.card, "minSaveMinor", 1, "rules", bad))).statusCode(), bad.toString());
    }

    @Test
    void aPausedBudgetBuysNothingAndKeepsItsHistory() throws Exception {
        Set b = budget(PER_ORDER, 10_000, true);
        String waits = wait(b, "p11", 400_000).path("id").asText();
        String at = "/allowance/" + b.allowance;
        assertEquals(403, b.s.post(at + "/pause", Map.of("proof", Shopper.proof("revoke", b.allowance, null))).statusCode(), "another confirmation");
        world.now.addAndGet(1_000);
        assertEquals("PAUSED", b.s.json(b.s.post(at + "/pause", Map.of("proof", Shopper.proof("pause", b.allowance, null))), 200).path("status").asText());
        JsonNode run = ask(b.s, "p11");
        assertTrue("NEEDS_ALLOWANCE".equals(run.path("state").asText()) && run.path("note").asText().contains("paused"), run.toString());
        assertEquals(409, b.s.post("/allowance/drafts", Map.of("perOrderMaxMinor", PER_ORDER, "monthlyMaxMinor", MONTHLY, "validDays", 90, "holder", b.s.holder())).statusCode());
        world.now.addAndGet(1_900_000);
        runs.carry(b.s.sub, waits);
        assertEquals("WAITING", s(b, "/runs/" + waits).path("state").asText(), "what it waits for goes on waiting");

        assertEquals("ACTIVE", b.s.json(b.s.post(at + "/resume", Map.of("proof", Shopper.proof("resume", b.allowance, null))), 200).path("status").asText());
        String order = asked(b, "p11").path("orderId").asText();
        world.now.addAndGet(1_000);
        b.s.post(at + "/revoke", Map.of("proof", Shopper.proof("revoke", b.allowance, null))).then().statusCode(200);
        assertEquals(409, b.s.post(at + "/resume", Map.of("proof", Shopper.proof("resume", b.allowance, null))).statusCode());
        JsonNode all = s(b, "/allowances").path("allowances"), r = all.path(0);
        assertEquals(1, all.size());
        assertEquals("REVOKED", r.path("allowance").path("status").asText());
        assertEquals("[SIGNED, CARD_APPROVED, PAUSED, RESUMED, REVOKED]", r.path("events").findValuesAsText("kind").toString());
        assertEquals(order, r.path("purchases").path(0).path("orderId").asText());
        assertEquals(r.path("purchases").path(0).path("amountMinor").asLong(), r.path("totalUsedMinor").asLong());
        assertEquals(3 * MONTHLY, r.path("totalMaxMinor").asLong());
    }

    @Inject Allowances allowances;

    @Test
    void theShopperIsToldOnceThatTheBudgetEndsSoonAndSeesItExpired() throws Exception {
        Set b = budget(PER_ORDER, 10_000, true);
        allowances.remind();
        assertFalse(told(b.s, "Renew it"));
        world.now.addAndGet(88 * 86_400_000L);
        allowances.remind();
        allowances.remind();
        assertTrue(told(b.s, "Renew it"));
        assertEquals(1, s(b, "/allowances").path("allowances").path(0).path("events").findValuesAsText("kind").stream().filter("REMINDED"::equals).count());
        world.now.addAndGet(3 * 86_400_000L);
        JsonNode r = s(b, "/allowances").path("allowances").path(0);
        assertEquals("EXPIRED", r.path("allowance").path("status").asText());
        assertEquals("EXPIRED", r.path("events").path(r.path("events").size() - 1).path("kind").asText());
    }

    @Test
    void revokingStopsTheAgentMidwayAndWithdrawsTheCardMandate() throws Exception {
        Set b = budget(PER_ORDER, 100_000, true);
        world.auctionOpen = true;
        String id = asked(b, "p1").path("id").asText();
        b.s.post("/allowance/" + b.allowance + "/revoke", Map.of("proof", Shopper.proof("revoke", b.allowance, null))).then().statusCode(200);
        assertEquals("CANCELLED", world.cardMandates.get(b.cardMandate).path("status").asText());
        world.auctionOpen = false;
        runs.carry(b.s.sub, id);
        assertEquals("APPROVE", s(b, "/runs/" + id).path("state").asText());
        assertTrue(!world.spent.containsKey(b.allowance) && world.executions.isEmpty());
        assertFalse(s(b, "/runs/" + id).has("orderId"));
    }

    @Test
    void aBudgetNeedsTheShoppersOwnCardAndAddress() throws Exception {
        Set b = budget(PER_ORDER, 10_000, true);
        Shopper s = new Shopper();
        String home = s.address();
        for (Map<String, Object> bad : java.util.List.<Map<String, Object>>of(Map.of("addressId", home, "cardRef", b.card, "minSaveMinor", 1),
                Map.of("addressId", b.home, "cardRef", b.card, "minSaveMinor", 1), Map.of("addressId", home, "minSaveMinor", 1)))
            assertTrue(s.post("/allowance/drafts", Map.of("perOrderMaxMinor", PER_ORDER, "monthlyMaxMinor", MONTHLY, "validDays", 90, "holder", s.holder(),
                    "budget", bad)).statusCode() >= 400, bad.toString());
    }

    /** p11 costs ₹4,999 and ₹4,499.10 with the budget's own card; the shopper waits for less, and the shop's price falls. */
    @Test
    void theAgentWaitsForThePriceThenBuysWithNobodyLooking() throws Exception {
        Set b = budget(PER_ORDER, 10_000, true);
        JsonNode run = wait(b, "p11", 400_000);
        String id = run.path("id").asText();
        assertEquals("WAITING", run.path("state").asText(), run.toString());
        assertTrue(run.path("routes").isEmpty() && !run.has("note"));
        world.now.addAndGet(1_900_000);
        runs.carry(b.s.sub, id);
        assertEquals("WAITING", s(b, "/runs/" + id).path("state").asText());
        assertEquals(world.now.get(), s(b, "/runs/" + id).path("watch").path("checkedAtMs").asLong(), "it looked");
        price("p11", 440_000);
        try {
            runs.carry(b.s.sub, id);
            assertEquals("WAITING", s(b, "/runs/" + id).path("state").asText(), "not before it is time to look again");
            world.now.addAndGet(1_900_000);
            runs.carry(b.s.sub, id);                            // the worker's pass
            JsonNode done = s(b, "/runs/" + id);
            assertEquals("DONE", done.path("state").asText(), done.toString());
            assertEquals(396_000L, world.spent.get(b.allowance));
            assertTrue(told(b.s, "inside your budget"));
            b.s.post("/runs/" + id + "/stop", "{}").then().statusCode(409);
        } finally {
            price("p11", 499_900);
        }
    }

    @Test
    void aStoppedOrExpiredWaitBuysNothing() throws Exception {
        Set b = budget(PER_ORDER, 10_000, true);
        String stopped = wait(b, "p11", 400_000).path("id").asText(), late = wait(b, "p11", 400_000).path("id").asText();
        JsonNode r = b.s.json(b.s.post("/runs/" + stopped + "/stop", "{}"), 200);
        assertEquals("NO_DEAL", r.path("state").asText());
        world.now.addAndGet(31L * 86_400_000);
        price("p11", 440_000);
        try {
            runs.carry(b.s.sub, stopped);
            runs.carry(b.s.sub, late);
            for (String id : java.util.List.of(stopped, late)) assertEquals("NO_DEAL", s(b, "/runs/" + id).path("state").asText());
            assertTrue(!world.spent.containsKey(b.allowance) && told(b.s, "didn't come down"));
        } finally {
            price("p11", 499_900);
        }
    }

    @Test
    void aWaitOutsideTheBudgetTellsTheShopperInsteadOfBuying() throws Exception {
        Set b = budget(PER_ORDER, 60_000, true);                // p11 saves less than ₹600
        String id = wait(b, "p11", 400_000).path("id").asText();
        price("p11", 440_000);
        try {
            world.now.addAndGet(1_900_000);
            runs.carry(b.s.sub, id);
            assertEquals("CHOOSE", s(b, "/runs/" + id).path("state").asText());
            assertTrue(told(b.s, "at the price you wanted") && !world.spent.containsKey(b.allowance));
        } finally {
            price("p11", 499_900);
        }
    }

    @Test
    void anAuctionNobodyWinsLeavesItWaiting() throws Exception {
        Set b = budget(PER_ORDER, 100_000, true);
        world.noAward = true;
        String id = wait(b, "p1", 9_000_000).path("id").asText();
        assertEquals("WAITING", s(b, "/runs/" + id).path("state").asText());
        world.noAward = false;
        world.now.addAndGet(1_900_000);
        runs.carry(b.s.sub, id);
        assertEquals("DONE", s(b, "/runs/" + id).path("state").asText());
    }

    @Test
    void aLinksPriceCannotBeWaitedFor() throws Exception {
        Set b = budget(PER_ORDER, 10_000, true);
        b.s.post("/runs", Map.of("link", "https://www.flipkart.com/x/p/itm1", "title", "Thing", "listMinor", 500_000, "maxPayMinor", 400_000)).then().statusCode(422);
        b.s.post("/runs", Map.of("productId", "p11", "maxPayMinor", 1)).then().statusCode(422);
    }

    private static JsonNode wait(Set b, String product, long maxPay) throws Exception {
        return b.s.json(b.s.post("/runs", Map.of("productId", product, "maxPayMinor", maxPay)), 201);
    }

    private static void put(JsonNode catalogue) {
        given().header("X-Difme-Operator", "ops-1").contentType("application/json").body(catalogue.toString()).put("/v1/operator/offermate/catalog").then().statusCode(200);
    }

    /** The operator puts a new price in the catalogue, keeping the rest. */
    private static void price(String product, long listMinor) throws Exception {
        ObjectNode c = (ObjectNode) Jose.JSON.readTree(given().header("X-Difme-Operator", "ops-1").get("/v1/operator/offermate/catalog").then().statusCode(200).extract().asString());
        for (JsonNode p : c.path("products")) if (product.equals(p.path("id").asText())) ((ObjectNode) p).put("listMinor", listMinor);
        given().header("X-Difme-Operator", "ops-1").contentType("application/json").body(c.toString()).put("/v1/operator/offermate/catalog").then().statusCode(200);
    }

    private static JsonNode s(Set b, String path) throws Exception {
        return b.s.json(b.s.get(path), 200);
    }
}
