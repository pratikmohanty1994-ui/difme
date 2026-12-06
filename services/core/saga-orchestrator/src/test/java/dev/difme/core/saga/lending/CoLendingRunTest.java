package dev.difme.core.saga.lending;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** ADR-025 co-lending wired to Fineract: each repayment's partner share posted once, reversals reversed. */
class CoLendingRunTest {
    static final LocalDate TODAY = LocalDate.of(2026, 12, 5);
    static final CoLending.Arrangement BANK = new CoLending.Arrangement("bank-a", 2000, 1600, 900);   // NBFC 20% at 16%, bank 80% at 9%
    static final LendingPolicy P = withPartners(LendingTest.P);

    static LendingPolicy withPartners(LendingPolicy base) {
        return new LendingPolicy(base.irac(), new LendingPolicy.CoLendingRules(base.coLending().minOriginatorShareBps(), Map.of("BANK-A-CLM", BANK)),
                base.collections(), new LendingPolicy.Gl(41, 42, 1, 51, 52));
    }

    @Test
    void theShippedPolicyNamesItsAccountsByCodeAndHasAPartner() {
        var p = LendingTest.P;
        assertEquals(BANK, p.coLending().partners().get("BANK-A-CLM"));
        var r = p.resolved(Map.of("DIFME-PROV-EXP", 7L, "DIFME-PROV-RES", 8L, "DIFME-CLM-CLEAR", 9L));
        assertEquals(new LendingPolicy.Gl(7, 8, 1, 9, 0, 0), r.gl(), "a code Fineract lacks stays 0: nothing is posted there");
        assertEquals(41, P.resolved(Map.of("DIFME-PROV-EXP", 7L)).gl().provisionExpense(), "an id in the policy wins");
    }

    static FineractBook.Repayment rep(String id, long principal, long interest, boolean reversed) {
        return new FineractBook.Repayment(id, principal, interest, reversed);
    }

    @Test
    void newRepaymentsOnPartnerLoansArePostedOnceAndReversalsReversed() {
        var run = new CoLendingRun(P);
        var funds = Map.of("11", "BANK-A-CLM", "12", "OWN-BOOK");
        var day1 = run.plan(funds, Map.of("11", List.of(rep("100", 100_000, 10_400, false), rep("101", 0, 0, false))), CoLendingRun.State.EMPTY);
        assertEquals(1, day1.postings().size(), "a zero repayment posts nothing; loan 12 is not co-lent");
        assertEquals(new CoLendingRun.Posting("11", "100", "bank-a", 87_200, "COLEND-11-100"), day1.postings().get(0), "80% principal + 9% on 80%");
        assertEquals(Map.of("bank-a", 87_200L), day1.payableMinor());
        assertEquals(Map.of("11", 101L), day1.state().posted());

        var again = run.plan(funds, Map.of("11", List.of(rep("100", 100_000, 10_400, false), rep("101", 0, 0, false))), day1.state());
        assertTrue(again.postings().isEmpty(), "the next day does not post the same repayment again");

        var day2 = run.plan(funds, Map.of("11", List.of(rep("100", 100_000, 10_400, true), rep("102", 50_000, 0, false), rep("103", 9, 9, true))),
                day1.state());
        assertEquals(List.of(new CoLendingRun.Posting("11", "100", "bank-a", -87_200, "COLEND-REV-11-100"),
                new CoLendingRun.Posting("11", "102", "bank-a", 40_000, "COLEND-11-102")), day2.postings(),
                "the reversed repayment is taken back; one undone before posting is skipped");
        assertEquals(Map.of("bank-a", -47_200L), day2.payableMinor());
        assertEquals(103L, day2.state().posted().get("11"));
        assertTrue(run.plan(funds, Map.of("11", List.of(rep("100", 100_000, 10_400, true))), day2.state()).postings().isEmpty(),
                "a reversal is posted once");
    }

    @Test
    void partnersInThePolicyAreValidated() {
        var bad = new LendingPolicy(P.irac(), new LendingPolicy.CoLendingRules(2000, Map.of("F", new CoLending.Arrangement("x", 500, 1600, 900))),
                P.collections(), P.gl());
        assertThrows(IllegalStateException.class, bad::validated, "the originator must keep its minimum share");
        assertSame(P, P.validated());
    }

    @Test
    void theDailyRunPostsPartnerSharesToFineractAndARetrySkipsWhatItPosted() throws Exception {
        var calls = new ArrayList<String>();
        var bodies = new ArrayList<JsonNode>();
        var postedRefs = new ArrayList<String>();
        FineractBook.Api api = (m, path, body) -> {
            calls.add(m + " " + path);
            if (path.startsWith("loans?")) return LendingPolicy.JSON.readTree("""
                {"pageItems":[
                  {"id":11,"clientId":7,"fundName":"BANK-A-CLM","status":{"active":true},"summary":{"totalOutstanding":9000}},
                  {"id":12,"clientId":8,"status":{"active":true},"summary":{"totalOutstanding":200}}]}""");
            if (path.startsWith("loans/11")) return LendingPolicy.JSON.readTree("""
                {"transactions":[
                  {"id":100,"type":{"disbursement":true},"principalPortion":10000},
                  {"id":101,"type":{"repayment":true},"principalPortion":1000,"interestPortion":104,"manuallyReversed":false}]}""");
            if (path.startsWith("journalentries?")) {
                var page = LendingPolicy.JSON.createObjectNode();
                var items = page.putArray("pageItems");
                postedRefs.forEach(r -> items.addObject().put("referenceNumber", r));   // what was posted today, on any GL
                return page;
            }
            bodies.add(body);
            postedRefs.add(body.path("referenceNumber").asText());
            return LendingPolicy.JSON.readTree("{\"transactionId\":\"J" + bodies.size() + "\"}");
        };
        var act = new PortfolioActivities(P, api, "INR");
        var out = act.runDay(TODAY.toString(), new PortfolioWorkflow.State(Map.of(), Map.of(), 0, null));
        assertEquals(List.of("COLEND-11-101"), out.coLending().postings().stream().map(CoLendingRun.Posting::reference).toList());
        JsonNode j = bodies.stream().filter(b -> b.path("referenceNumber").asText().startsWith("COLEND")).findFirst().orElseThrow();
        assertEquals(51, j.path("debits").get(0).path("glAccountId").asLong(), "out of co-lending clearing");
        assertEquals(52, j.path("credits").get(0).path("glAccountId").asLong(), "into the partner payable");
        assertEquals("872.00", j.path("credits").get(0).path("amount").asText());
        assertFalse(calls.contains("GET loans/12?associations=transactions"), "own-book loans are not read");

        int before = bodies.size();
        var retry = act.runDay(TODAY.toString(), new PortfolioWorkflow.State(Map.of(), Map.of(), 0, null));   // the activity retried with the same state
        assertEquals(1, retry.coLending().postings().size());
        assertEquals(before, bodies.size(), "a retry of the same day posts neither the provision nor the share twice");
        assertEquals(Set.of(), Set.copyOf(retry.coLending().state().reversed()));
    }

    /** ADR-025: a completed pay-out is booked payable → escrow bank once; a partner without accounts is not paid. */
    @Test
    void aCompletedPayoutIsBookedOnceFromThePayableToTheEscrowBank() throws Exception {
        var p = new LendingPolicy(P.irac(), new LendingPolicy.CoLendingRules(P.coLending().minOriginatorShareBps(), P.coLending().partners(),
                Map.of("bank-a", new LendingPolicy.PartnerSettlement("0190b3a2-0000-7000-8000-000000000001", "0190b3a2-0000-7000-8000-000000000002", "BANKA"))),
                P.collections(), new LendingPolicy.Gl(41, 42, 1, 51, 52, 53));
        var bodies = new ArrayList<JsonNode>();
        var postedRefs = new ArrayList<String>();
        FineractBook.Api api = (m, path, body) -> {
            if (path.startsWith("glaccounts")) return LendingPolicy.JSON.readTree("[]");
            if (path.startsWith("journalentries?")) {
                var page = LendingPolicy.JSON.createObjectNode();
                var items = page.putArray("pageItems");
                postedRefs.forEach(r -> items.addObject().put("referenceNumber", r));
                return page;
            }
            bodies.add(body);
            postedRefs.add(body.path("referenceNumber").asText());
            return LendingPolicy.JSON.readTree("{\"transactionId\":\"J" + bodies.size() + "\"}");
        };
        var act = new PortfolioActivities(p, api, "INR");
        assertNull(act.pay("0190b3a2-0000-7000-8000-000000000003", "bank-z", 100, "COLEND-SETTLE-bank-z-" + TODAY), "no settlement accounts");
        act.book("bank-a", 87_200, TODAY.toString(), "COLEND-SETTLE-bank-a-" + TODAY, "pay-1");
        act.book("bank-a", 87_200, TODAY.toString(), "COLEND-SETTLE-bank-a-" + TODAY, "pay-1");   // the activity retried
        assertEquals(1, bodies.size(), "booked once");
        assertEquals(52, bodies.get(0).path("debits").get(0).path("glAccountId").asLong(), "out of the partner payable");
        assertEquals(53, bodies.get(0).path("credits").get(0).path("glAccountId").asLong(), "out of the escrow bank account");
        assertEquals("872.00", bodies.get(0).path("credits").get(0).path("amount").asText());
    }
}
