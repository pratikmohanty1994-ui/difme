package dev.difme.offermate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import dev.difme.offermate.agent.Orders;
import dev.difme.offermate.agent.Runs;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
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

    @BeforeEach
    void reset() {
        world.reset();
        orders.kicker(id -> {});
    }

    private record Set(Shopper s, String allowance, String home, String card, String cardMandate) {}

    private Set budget(long perOrder, long minSave, boolean cardApproves) throws Exception {
        Shopper s = new Shopper();
        String home = s.address();
        String url = s.json(s.post("/cards/enrolments", null), 201).path("consentUrl").asText();
        world.finishEnrolment(url.substring(url.lastIndexOf('/') + 1), "437551", "0015", "Visa");
        String card = s.json(s.get("/cards"), 200).get(0).path("ref").asText();
        String id = s.budget(perOrder, MONTHLY, home, card, minSave);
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

    private static boolean told(Shopper s, String text) throws Exception {
        return s.json(s.get("/notices"), 200).findValues("text").stream().anyMatch(t -> t.asText().contains(text));
    }

    @Test
    void theAgentBuysOnTheExchangeWhileNobodyIsLooking() throws Exception {
        Set b = budget(PER_ORDER, 100_000, true);
        world.auctionOpen = true;
        JsonNode run = ask(b.s, "p1");
        String id = run.path("id").asText();
        assertEquals("AUCTION", run.path("state").asText(), "asked once; the agent already took the way it found: " + run);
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

        runs.carry(b.s.sub, id);
        assertEquals(1, s(b, "/orders").size(), "carried again: nothing more is bought");
        assertEquals(6_749_903L, world.spent.get(b.allowance));
    }

    @Test
    void theAgentPaysWithTheBudgetsCardAsOftenAsTheBudgetAllows() throws Exception {
        Set b = budget(PER_ORDER, 10_000, true);
        JsonNode mandate = world.cardMandates.get(b.cardMandate);
        assertTrue(mandate.path("autonomous").asBoolean());
        assertEquals("600000.00", mandate.path("limit").asText(), "three months of the monthly limit");
        assertTrue(mandate.path("merchants").toString().contains("DIFME shop"));
        for (int i = 1; i <= 2; i++) {
            JsonNode run = ask(b.s, "p11");
            assertEquals("DONE", run.path("state").asText(), "no auction, so it is bought in the asking: " + run);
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
        String oid = ask(b.s, "p11").path("orderId").asText();
        b.s.delete("/addresses/" + b.home).then().statusCode(204);
        orders.carry(oid);
        assertEquals("FAILED", s(b, "/orders/" + oid).path("state").asText());
        assertEquals("ACTIVE", world.cardMandates.get(b.cardMandate).path("status").asText());
        // the budget named that address: the next purchase waits, and only the shopper can send it elsewhere
        JsonNode run = ask(b.s, "p11");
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
        assertTrue(run.toString().contains("Needs your choice"));
        runs.carry(picky.s.sub, run.path("id").asText());
        assertEquals("CHOOSE", s(picky, "/runs/" + run.path("id").asText()).path("state").asText());
        assertTrue(!world.spent.containsKey(picky.allowance) && !world.spent.containsKey(waiting.allowance) && world.storeOrders.isEmpty());
        Set small = budget(50_000, 10_000, true);
        assertEquals("NEEDS_ALLOWANCE", ask(small.s, "p11").path("state").asText(), "over the budget's most per order");
    }

    @Test
    void revokingStopsTheAgentMidwayAndWithdrawsTheCardMandate() throws Exception {
        Set b = budget(PER_ORDER, 100_000, true);
        world.auctionOpen = true;
        String id = ask(b.s, "p1").path("id").asText();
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

    private static JsonNode s(Set b, String path) throws Exception {
        return b.s.json(b.s.get(path), 200);
    }
}
