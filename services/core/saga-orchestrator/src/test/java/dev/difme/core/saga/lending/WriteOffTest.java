package dev.difme.core.saga.lending;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** ADR-025: loss assets charged off in Fineract and written off against their provision; recoveries booked as income. */
class WriteOffTest {
    static final LocalDate TODAY = LocalDate.of(2026, 12, 6);
    static final LendingPolicy P = new LendingPolicy(LendingTest.P.irac(), LendingTest.P.coLending(), LendingTest.P.collections(),
            new LendingPolicy.Gl(41, 42, 1, 0, 0, 0, 61, 62), Map.of(), new LendingPolicy.WriteOff(List.of("LOSS"), "LOSS_ASSET"));

    @Test
    void aLossIsChargedOffItsProvisionUsedAndARecoveryCounted() {
        var loans = List.of(
                new Irac.Loan("1", "a", 100_000, 0, 0, null, false),             // standard: 0.40% = 400
                new Irac.Loan("2", "b", 50_000, 0, 200, null, false),            // identified as loss below: 100%
                new Irac.Loan("3", "c", 30_000, 0, 400, null, false, true));     // written off earlier at 40,000: 10,000 recovered
        var in = new PortfolioRun.Input(loans, Map.of(), Map.of(), 60_400, new AssetState(Set.of("2"), Map.of("3", 40_000L), Map.of()));
        var out = new PortfolioRun(P).run(in, TODAY);
        assertEquals(List.of(new PortfolioRun.ChargeOff("2", 50_000, 50_000)), out.chargeOffs());
        assertEquals(400, out.provisionRequiredMinor(), "written-off loans are out of the book");
        assertEquals(400 - (60_400 - 50_000), out.provisionDeltaMinor(), "the used provision leaves with the write-off, not into income");
        assertEquals(100_000, out.bookMinor());
        assertEquals(0, out.grossNpaMinor());
        assertEquals(10_000, out.recoveredMinor());
        assertEquals(Map.of("2", 50_000L, "3", 30_000L), out.assets().writtenOff());
        assertEquals(Set.of(), out.assets().lossIdentified(), "done with once written off");
        assertEquals(Irac.Asset.LOSS, out.results().get(2).asset());
        assertEquals(0, out.results().get(2).provisionMinor());
    }

    @Test
    void theDailyRunChargesOffInFineractAndBooksTheWriteOffOnce() throws Exception {
        var calls = new ArrayList<String>();
        var bodies = new ArrayList<JsonNode>();
        var posted = new ArrayList<String>();
        boolean[] chargedOff = {false};
        FineractBook.Api api = (m, path, body) -> {
            calls.add(m + " " + path);
            if (path.startsWith("loans?")) return LendingPolicy.JSON.readTree("""
                {"pageItems":[{"id":21,"clientId":7,"chargedOff":%s,"status":{"active":true},"summary":{"totalOutstanding":500}}]}"""
                    .formatted(chargedOff[0]));
            if (path.equals("codes")) return LendingPolicy.JSON.readTree("[{\"id\":5,\"name\":\"ChargeOffReasons\"}]");
            if (path.equals("codes/5/codevalues")) return LendingPolicy.JSON.readTree("[{\"id\":9,\"name\":\"LOSS_ASSET\"}]");
            if (path.startsWith("journalentries?")) {
                var page = LendingPolicy.JSON.createObjectNode();
                var items = page.putArray("pageItems");
                posted.forEach(r -> items.addObject().put("referenceNumber", r));
                return page;
            }
            if (path.startsWith("loans/21/transactions?command=chargeOff")) {
                assertEquals(9, body.path("chargeOffReasonId").asLong());
                assertEquals("CHARGEOFF-21", body.path("externalId").asText());
                chargedOff[0] = true;
                return LendingPolicy.JSON.readTree("{\"resourceId\":77}");
            }
            bodies.add(body);
            posted.add(body.path("referenceNumber").asText());
            return LendingPolicy.JSON.readTree("{\"transactionId\":\"J" + bodies.size() + "\"}");
        };
        var act = new PortfolioActivities(P, api, "INR");
        var state = new PortfolioWorkflow.State(Map.of(), Map.of(), 500, null, null, new AssetState(Set.of("21"), Map.of(), Map.of()));
        var out = act.runDay(TODAY.toString(), state);
        assertTrue(calls.contains("POST loans/21/transactions?command=chargeOff"), calls.toString());
        JsonNode wo = bodies.stream().filter(b -> b.path("referenceNumber").asText().equals("WRITEOFF-21")).findFirst().orElseThrow();
        assertEquals(42, wo.path("debits").get(0).path("glAccountId").asLong(), "against the provision reserve");
        assertEquals("500.00", wo.path("debits").get(0).path("amount").asText());
        assertEquals(61, wo.path("credits").get(0).path("glAccountId").asLong(), "into written-off loans");
        assertEquals(0, out.provisionDeltaMinor(), "no provision journal: the held 500 went with the write-off");

        int before = bodies.size();
        var next = act.runDay(TODAY.plusDays(1).toString(), new PortfolioWorkflow.State(Map.of(), Map.of(), 0, null, null, out.assets()));
        assertEquals(List.of(), next.chargeOffs(), "already charged off in Fineract");
        assertEquals(before, bodies.size(), "nothing posted again");
        assertEquals(1, calls.stream().filter(c -> c.contains("command=chargeOff")).count());
    }

    @Test
    void onlyLossOrDoubtful3MayBeWrittenOff() {
        var bad = new LendingPolicy(P.irac(), P.coLending(), P.collections(), P.gl(), Map.of(), new LendingPolicy.WriteOff(List.of("SUBSTANDARD"), null));
        assertThrows(IllegalStateException.class, bad::validated);
    }
}
