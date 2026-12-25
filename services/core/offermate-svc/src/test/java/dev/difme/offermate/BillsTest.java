package dev.difme.offermate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import dev.difme.offermate.agent.Bills;
import dev.difme.offermate.store.Db;
import dev.difme.offermate.store.Store;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Bills: one limit agreed at the bank, then paid every month inside it and never above it (ADR-043). */
@QuarkusTest
class BillsTest {
    private static final long DAY = 86_400_000L;
    @Inject World world;
    @Inject Bills bills;
    @Inject Store store;
    @Inject Db db;

    @BeforeEach
    void reset() { world.reset(); }

    private static JsonNode added(Shopper s, String account) throws Exception {
        return s.json(s.post("/bills", Map.of("billerId", "sim-power", "account", account)), 201);
    }

    /** Asks for the limit; answers the state the bank's app brings back. */
    private String ask(Shopper s, String id, long max) throws Exception {
        String url = s.json(s.post("/bills/" + id + "/limit", Map.of("monthlyMaxMinor", max)), 201).path("approvalUrl").asText();
        return url.substring(url.indexOf("request_uri=") + 12);
    }

    private static Map<String, Object> back(String state, String code) {
        Map<String, Object> m = new LinkedHashMap<>(Map.of("state", state, "iss", "https://bank.example"));
        if (code != null) m.put("code", code);
        return m;
    }

    private JsonNode limited(Shopper s, String id, long max) throws Exception {
        String state = ask(s, id, max);
        return s.json(s.post("/bills/return", back(state, world.approve(state))), 200);
    }

    /** The worker's passes, some time later. */
    private void later(long ms) {
        world.now.addAndGet(ms);
        for (Store.DueBill b : store.dueBills(world.now.get(), 50)) bills.carry(b.customer(), b.id());
    }

    private static JsonNode only(Shopper s) throws Exception {
        return s.json(s.get("/bills"), 200).path("bills").path(0);
    }

    @Test
    void oneLimitPaysEveryMonth() throws Exception {
        Shopper s = new Shopper();
        JsonNode l = s.json(s.get("/bills"), 200);
        assertTrue(l.path("available").asBoolean() && l.path("simulated").asBoolean());
        JsonNode b = added(s, "PW12345");
        assertEquals("NONE", b.path("permission").asText());
        assertEquals("•••• 45", b.path("account").asText());
        assertEquals(45_000, b.path("due").path("amountMinor").asLong());
        String id = b.path("id").asText(), state = ask(s, id, 60_000);
        assertEquals("ASKED", only(s).path("permission").asText());
        JsonNode asked = world.bankAsked.get(state);
        assertEquals("bill:pw12345 60000 60000 1 month", String.join(" ", asked.path("payee").asText(), asked.path("per_payment_minor").asText(), asked.path("per_period_minor").asText(),
                asked.path("period_count").asText(), asked.path("period").asText()));

        JsonNode r = s.json(s.post("/bills/return", back(state, world.approve(state))), 200);
        assertEquals("ACTIVE 60000 PAID R-1", String.join(" ", r.path("permission").asText(), r.path("limitMinor").asText(), r.path("due").path("state").asText(), r.path("due").path("receipt").asText()));
        s.json(s.post("/bills/" + id + "/pay", Map.of()), 200);
        assertEquals(1, world.bankPaid.size(), "a paid bill is not paid again");

        world.billPeriod = "2026-12";
        world.billState = "DUE";
        world.billAmount = 59_900;
        later(DAY + 1);
        assertEquals(2, world.bankPaid.size());
        assertEquals("PAID", only(s).path("due").path("state").asText());
        assertEquals(1, world.bankAsked.size(), "the bank was asked once");
        String kept = db.tx(c -> { try (var q = c.createStatement().executeQuery("SELECT doc FROM om_bill")) { StringBuilder x = new StringBuilder(); while (q.next()) x.append(q.getString(1)); return x.toString(); } });
        assertFalse(kept.contains("PW12345") || kept.contains("refresh-"), "account number and token are sealed");
    }

    @Test
    void aboveTheLimitIsTheShoppersToDecide() throws Exception {
        Shopper s = new Shopper();
        String id = added(s, "PW20001").path("id").asText();
        JsonNode r = limited(s, id, 40_000);
        assertEquals("DUE Above your monthly limit", r.path("due").path("state").asText() + " " + r.path("due").path("reason").asText());
        later(DAY + 1);
        assertTrue(world.bankPaid.isEmpty());
        assertEquals(1, s.json(s.get("/notices"), 200).findValuesAsText("text").stream().filter(t -> t.contains("above your monthly limit")).count(), "told once a month");
        assertEquals("PAID", limited(s, id, 50_000).path("due").path("state").asText());
        later(DAY + 1);
        assertEquals(1, world.bankGrants.size(), "the replaced permission is ended at the bank");
    }

    @Test
    void anApprovalWorksOnlyForWhoAskedAndOnce() throws Exception {
        Shopper s = new Shopper(), other = new Shopper();
        String state = ask(s, added(s, "PW30001").path("id").asText(), 60_000), code = world.approve(state);
        other.post("/bills/return", back(state, code)).then().statusCode(404);
        Map<String, Object> mixed = back(state, code);
        mixed.put("iss", "https://elsewhere.example");
        s.post("/bills/return", mixed).then().statusCode(404);
        s.post("/bills/return", back(state, code)).then().statusCode(200);
        s.post("/bills/return", back(state, code)).then().statusCode(404);
        String no = ask(s, added(s, "PW30002").path("id").asText(), 60_000);
        assertEquals("NONE", s.json(s.post("/bills/return", back(no, null)), 200).path("permission").asText());
    }

    @Test
    void anUnansweredPaymentIsAskedAboutNotRepeated() throws Exception {
        Shopper s = new Shopper();
        String id = added(s, "PW40001").path("id").asText();
        world.bankSays = "HELD";
        assertEquals("WAITING", limited(s, id, 60_000).path("due").path("state").asText());
        s.delete("/bills/" + id).then().statusCode(409);
        world.bankSays = "SETTLED";
        later(Bills.LATER + 1);
        assertEquals("PAID", only(s).path("due").path("state").asText());
        assertEquals(1, world.bankPaid.size());
    }

    private long told(Shopper s, String what) throws Exception {
        return s.json(s.get("/notices"), 200).findValuesAsText("text").stream().filter(t -> t.contains(what)).count();
    }

    @Test
    void aBillTheBillerRefusesWaitsForTheShopper() throws Exception {
        Shopper s = new Shopper();
        String id = added(s, "PW60001").path("id").asText();
        world.billerRefuses = true;
        JsonNode due = limited(s, id, 60_000).path("due");
        assertEquals("DUE The biller didn't take it; the money goes back to your account", due.path("state").asText() + " " + due.path("reason").asText());
        later(DAY + 1);
        later(DAY + 1);
        assertEquals(1, world.bankPaid.size(), "the money isn't sent out and back every day");
        assertEquals(1, told(s, "didn't take this month's payment"));
        assertTrue(only(s).path("due").path("reason").asText().startsWith("The biller didn't take it"));

        world.billerRefuses = false;
        assertEquals("PAID", s.json(s.post("/bills/" + id + "/pay", Map.of()), 200).path("due").path("state").asText());
        assertEquals(2, world.bankPaid.size(), "another try is another payment");
    }

    @Test
    void aBillRefusedLastMonthIsPaidThisMonth() throws Exception {
        Shopper s = new Shopper();
        String id = added(s, "PW60002").path("id").asText();
        world.bankSays = "REFUSED";
        assertEquals("Your bank didn't allow this payment", limited(s, id, 60_000).path("due").path("reason").asText());
        later(DAY + 1);
        assertEquals(1, told(s, "Your bank didn't allow"));
        world.bankSays = "SETTLED";
        later(DAY + 1);
        assertEquals("DUE", only(s).path("due").path("state").asText(), "left to the shopper");
        world.billPeriod = "2026-12";
        later(DAY + 1);
        assertEquals("PAID", only(s).path("due").path("state").asText());
    }

    @Test
    void whatTheBankEndedIsEndedHere() throws Exception {
        Shopper s = new Shopper();
        String id = added(s, "PW50001").path("id").asText();
        limited(s, id, 60_000);
        world.bankGrants.clear();
        world.billPeriod = "2026-12";
        world.billState = "DUE";
        later(DAY + 1);
        assertEquals("ENDED", only(s).path("permission").asText());
        s.delete("/bills/" + id).then().statusCode(204);
        assertEquals(0, s.json(s.get("/bills"), 200).path("bills").size());
    }

    @Test
    void removingEndsThePermission() throws Exception {
        Shopper s = new Shopper(), other = new Shopper();
        String id = added(s, "PW60001").path("id").asText();
        limited(s, id, 60_000);
        other.delete("/bills/" + id).then().statusCode(404);
        other.post("/bills/" + id + "/pay", Map.of()).then().statusCode(404);
        s.delete("/bills/" + id).then().statusCode(204);
        assertTrue(world.bankGrants.isEmpty());
    }

    @Test
    void accountsAreChecked() throws Exception {
        Shopper s = new Shopper();
        for (String bad : new String[] {"EL12345", "PW1", "1234-5678-9012", "PW 1 2", ""})
            s.post("/bills", Map.of("billerId", "sim-power", "account", bad)).then().statusCode(422);
        s.post("/bills", Map.of("billerId", "nobody", "account", "PW12345")).then().statusCode(404);
        assertTrue(world.billAccounts.isEmpty(), "none of them reached a biller");
        JsonNode none = added(s, "PW70000");
        assertTrue(none.path("due").isMissingNode());
        s.post("/bills/" + none.path("id").asText() + "/limit", Map.of("monthlyMaxMinor", 60_000)).then().statusCode(409);
        added(s, "PW70001");
        s.post("/bills", Map.of("billerId", "sim-power", "account", "PW70001")).then().statusCode(409);
        for (long max : new long[] {9_999, 10_000_001}) s.post("/bills/" + only(s).path("id").asText() + "/limit", Map.of("monthlyMaxMinor", max)).then().statusCode(422);
        world.billsDown = true;
        s.post("/bills", Map.of("billerId", "sim-power", "account", "PW70002")).then().statusCode(503);
        assertEquals(2, s.json(s.get("/bills"), 200).path("bills").size(), "what is kept is shown anyway");
    }
}
