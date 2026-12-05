package dev.difme.core.saga.lending;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class LendingTest {
    static final LendingPolicy P = LendingPolicy.load();
    static final LocalDate TODAY = LocalDate.of(2026, 12, 5);
    final Irac irac = new Irac(P);

    static Irac.Loan loan(String id, String who, long out, long sec, int dpd) {
        return new Irac.Loan(id, who, out, sec, dpd, null, false);
    }

    @Test
    void smaBucketsAndNpaAt90Dpd() {
        assertEquals(Irac.Asset.STANDARD, irac.classify(loan("a", "x", 100_000, 0, 0), TODAY).asset());
        assertEquals(Irac.Asset.SMA_0, irac.classify(loan("a", "x", 100_000, 0, 1), TODAY).asset());
        assertEquals(Irac.Asset.SMA_0, irac.classify(loan("a", "x", 100_000, 0, 30), TODAY).asset());
        assertEquals(Irac.Asset.SMA_1, irac.classify(loan("a", "x", 100_000, 0, 31), TODAY).asset());
        assertEquals(Irac.Asset.SMA_2, irac.classify(loan("a", "x", 100_000, 0, 90), TODAY).asset());
        Irac.Result npa = irac.classify(loan("a", "x", 100_000, 0, 91), TODAY);
        assertEquals(Irac.Asset.SUBSTANDARD, npa.asset());
        assertFalse(npa.accrueInterest(), "no income recognised on an NPA");
        assertEquals(TODAY, npa.npaSince(), "NPA from the 91st day");
        // standard provision 0.40%, rounded up
        assertEquals(401, irac.classify(loan("a", "x", 100_001, 0, 0), TODAY).provisionMinor());
    }

    @Test
    void npaAgeing() {
        LocalDate since = TODAY.minusMonths(13);
        Irac.Loan l = new Irac.Loan("a", "x", 1_000_000, 600_000, 500, since, false);
        Irac.Result r = irac.classify(l, TODAY);
        assertEquals(Irac.Asset.DOUBTFUL_1, r.asset());
        // secured 600000 at 25%, unsecured 400000 in full
        assertEquals(150_000 + 400_000, r.provisionMinor());
        assertEquals(Irac.Asset.DOUBTFUL_2, irac.classify(new Irac.Loan("a", "x", 1_000_000, 600_000, 900, TODAY.minusMonths(30), false), TODAY).asset());
        assertEquals(Irac.Asset.DOUBTFUL_3, irac.classify(new Irac.Loan("a", "x", 1_000_000, 600_000, 2000, TODAY.minusMonths(49), false), TODAY).asset());
        Irac.Result loss = irac.classify(new Irac.Loan("a", "x", 1_000_000, 600_000, 10, null, true), TODAY);
        assertEquals(Irac.Asset.LOSS, loss.asset());
        assertEquals(1_000_000, loss.provisionMinor());
        // sub-standard: secured 15%, unsecured portion 25%
        assertEquals(15_000, irac.classify(loan("a", "x", 100_000, 100_000, 120), TODAY).provisionMinor());
        assertEquals(15_000 / 2 + 25_000 / 2, irac.classify(loan("a", "x", 100_000, 50_000, 120), TODAY).provisionMinor());
    }

    @Test
    void npaUpgradedOnlyWhenArrearsCleared() {
        LocalDate since = TODAY.minusDays(20);
        assertEquals(Irac.Asset.SUBSTANDARD, irac.classify(new Irac.Loan("a", "x", 100_000, 0, 45, since, false), TODAY).asset(),
                "DPD back under 90 is still an NPA");
        Irac.Result up = irac.classify(new Irac.Loan("a", "x", 100_000, 0, 0, since, false), TODAY);
        assertEquals(Irac.Asset.STANDARD, up.asset());
        assertNull(up.npaSince());
        assertTrue(up.accrueInterest());
    }

    @Test
    void borrowerLevelAndPortfolioRun() {
        List<Irac.Loan> book = List.of(loan("1", "alice", 1_000_000, 0, 0), loan("2", "alice", 500_000, 0, 120),
                loan("3", "bob", 2_000_000, 0, 45), loan("4", "carol", 300_000, 0, 5));
        var promises = Map.of("4", new Collections.Promise(10_000, TODAY.minusDays(10), 0));
        PortfolioRun.Output out = new PortfolioRun(P).run(new PortfolioRun.Input(book, Map.of(), promises, 10_000), TODAY);
        Map<String, Irac.Asset> a = new java.util.HashMap<>();
        out.results().forEach(r -> a.put(r.id(), r.asset()));
        assertEquals(Irac.Asset.SUBSTANDARD, a.get("1"), "alice's other loan drags this one into NPA");
        assertEquals(Irac.Asset.SUBSTANDARD, a.get("2"));
        assertEquals(Irac.Asset.SMA_1, a.get("3"));
        assertEquals(1_500_000, out.grossNpaMinor());
        assertEquals(3_800_000, out.bookMinor());
        long req = 375_000 + 8_000 + 1_200; // alice 25% of 1.5m unsecured; bob 0.4% of 2m; carol 0.4% of 300k
        assertEquals(req, out.provisionRequiredMinor());
        assertEquals(req - 10_000, out.provisionDeltaMinor());
        assertEquals(2, out.npaSince().size());
        var bob = out.cases().stream().filter(c -> c.loanId().equals("3")).findFirst().orElseThrow();
        assertEquals(Collections.Action.TELE_CALL, bob.action());
        var carol = out.cases().stream().filter(c -> c.loanId().equals("4")).findFirst().orElseThrow();
        assertEquals(Collections.PromiseState.BROKEN, carol.promise());
        assertEquals(Collections.Action.TELE_CALL, carol.action(), "broken promise escalates the SMA-0 reminder");
    }

    @Test
    void collections() {
        var c = new Collections(P);
        assertEquals(Collections.Action.REMINDER, c.assess("l", Irac.Asset.SMA_0, 3, 1, 0, null, TODAY).action());
        assertEquals(Collections.Action.FIELD_VISIT, c.assess("l", Irac.Asset.SMA_2, 75, 1, 0, null, TODAY).action());
        assertEquals(Collections.Action.LEGAL, c.assess("l", Irac.Asset.SUBSTANDARD, 100, 50_000, 0, null, TODAY).action());
        assertEquals(Collections.Action.SARFAESI, c.assess("l", Irac.Asset.SUBSTANDARD, 100, 20_000_000, 30_000_000, null, TODAY).action());
        var open = c.assess("l", Irac.Asset.SMA_1, 40, 1, 0, new Collections.Promise(5_000, TODAY.plusDays(3), 0), TODAY);
        assertEquals(Collections.PromiseState.ACTIVE, open.promise());
        assertEquals(Collections.Action.NONE, open.action());
        // within grace: still active
        assertEquals(Collections.PromiseState.ACTIVE, c.assess("l", Irac.Asset.SMA_1, 40, 1, 0, new Collections.Promise(5_000, TODAY.minusDays(2), 0), TODAY).promise());
        var broken = c.assess("l", Irac.Asset.SMA_1, 40, 1, 0, new Collections.Promise(5_000, TODAY.minusDays(3), 1_000), TODAY);
        assertEquals(Collections.Action.FIELD_VISIT, broken.action());
        var cured = c.assess("l", Irac.Asset.STANDARD, 0, 1, 0, new Collections.Promise(5_000, TODAY, 5_000), TODAY);
        assertTrue(cured.cured());
        assertEquals(Collections.Action.NONE, cured.action());
    }

    @Test
    void collectionsQueueIsMostUrgentFirstWithoutCuredLoans() {
        var c = new Collections(P);
        var cases = java.util.List.of(
                c.assess("sma0", Irac.Asset.SMA_0, 3, 9_000, 0, null, TODAY),
                c.assess("legal", Irac.Asset.SUBSTANDARD, 100, 50_000, 0, null, TODAY),
                c.assess("ptp", Irac.Asset.SMA_1, 40, 7_000, 0, new Collections.Promise(5_000, TODAY.plusDays(3), 0), TODAY),
                c.assess("visit-old", Irac.Asset.SMA_2, 85, 1_000, 0, null, TODAY),
                c.assess("visit-new", Irac.Asset.SMA_2, 65, 2_000, 0, null, TODAY),
                c.assess("cured", Irac.Asset.STANDARD, 0, 4_000, 0, new Collections.Promise(5_000, TODAY, 5_000), TODAY));
        var out = new PortfolioRun.Output(TODAY, java.util.List.of(), cases, Map.of(), 0, 0, 50_000, 1_000_000);
        var v = CollectionsQueue.of(out);
        assertEquals(java.util.List.of("legal", "visit-old", "visit-new", "sma0", "ptp"), v.rows().stream().map(CollectionsQueue.Row::loanId).toList());
        assertEquals(5, v.open());
        assertEquals(69_000, v.outstandingMinor());
        assertEquals(500, v.grossNpaBps());
        var ptp = v.rows().get(4);
        assertEquals("ACTIVE", ptp.promise());
        assertEquals("NONE", ptp.action(), "contact paused while the promise is open");
        assertEquals(5_000L, ptp.promisedMinor());
        assertEquals(TODAY.plusDays(3).toString(), ptp.promisedBy());
        assertEquals(0, CollectionsQueue.of(null).open(), "before the first run: an empty queue");
    }

    @Test
    void coLending() {
        var cl = new CoLending(P);
        var a = cl.validate(new CoLending.Arrangement("bank", 2000, 1600, 900)); // NBFC 20% at 16%, bank 80% at 9%
        assertThrows(IllegalArgumentException.class, () -> cl.validate(new CoLending.Arrangement("bank", 1999, 1600, 900)));
        assertEquals(new CoLending.Split(200_001, 800_000), cl.split(a, 1_000_001));
        assertEquals(1040, cl.blendedRateBps(a));
        var s = cl.allocate(a, 100_000, 10_400);
        assertEquals(80_000, s.partnerPrincipalMinor());
        assertEquals(7_200, s.partnerInterestMinor(), "bank: 9% on its 80%");
        assertEquals(3_200, s.originatorInterestMinor());
        assertEquals(100_000 + 10_400, s.partnerTotal() + s.originatorPrincipalMinor() + s.originatorInterestMinor());
    }

    @Test
    void policyIsValidated() {
        var bad = new LendingPolicy(new LendingPolicy.Irac(60, 30, 90, 12, 24, 48, P.irac().provisionBps(), true), P.coLending(), P.collections(), P.gl());
        assertThrows(IllegalStateException.class, bad::validated);
    }

    @Test
    void fineractBookReadsLoansAndPostsBalancedProvision() throws Exception {
        var calls = new ArrayList<String>();
        var bodies = new ArrayList<JsonNode>();
        FineractBook.Api api = (m, path, body) -> {
            calls.add(m + " " + path);
            if (body != null) bodies.add(body);
            if (path.startsWith("loans")) return LendingPolicy.JSON.readTree("""
                {"pageItems":[
                  {"id":11,"clientId":7,"status":{"active":true},"summary":{"totalOutstanding":1500.50,"overdueSinceDate":[2026,8,1]},"collateral":[{"value":1000}]},
                  {"id":12,"clientId":8,"status":{"active":true},"summary":{"totalOutstanding":200},"delinquent":{"delinquentDays":12}},
                  {"id":13,"clientId":9,"status":{"active":false},"summary":{"totalOutstanding":5}},
                  {"id":14,"clientId":9,"status":{"active":true},"summary":{"totalOutstanding":0}}]}""");
            return LendingPolicy.JSON.readTree("{\"transactionId\":\"J1\"}");
        };
        var book = new FineractBook(api, new LendingPolicy.Gl(41, 42, 1));
        var loans = book.loans(TODAY);
        assertEquals(2, loans.size());
        assertEquals(new Irac.Loan("11", "7", 150_050, 100_000, 126, null, false), loans.get(0));
        assertEquals(12, loans.get(1).dpd());
        assertEquals("J1", book.postProvision(-12_345, "INR", TODAY, "IRAC-2026-12-05"));
        JsonNode j = bodies.get(0);
        assertEquals(42, j.path("debits").get(0).path("glAccountId").asLong(), "a release debits the reserve");
        assertEquals("123.45", j.path("credits").get(0).path("amount").asText());
        assertNull(new FineractBook(api, new LendingPolicy.Gl(0, 0, 1)).postProvision(5, "INR", TODAY, "x"), "no GLs, nothing posted");
        assertNull(book.postProvision(0, "INR", TODAY, "x"));
        assertEquals(2, calls.size());
    }
}
