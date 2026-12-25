package dev.difme.exchange.svc.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.difme.exchange.kernel.Reputation;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** ADR-036 registries: identity (own card only), payment-gated reputation, validation log; wired to the job machine. */
class RegistriesTest {
    static final String PLATFORM = "did:web:partners.difme.local";

    static Registries.AgentCard card(String spiffe, List<Integer> tiers) {
        return new Registries.AgentCard(null, spiffe, PLATFORM, "https://p.difme.local/mcp", null, tiers, null, 0);
    }

    static int status(Runnable r) {
        return assertThrows(TaskMarket.Refused.class, r::run).status;
    }

    @Test
    void anAgentRegistersOnlyItsOwnWorkloadAndOneCardPerWorkload() {
        Registries reg = new Registries(() -> 1L, 100_000);
        assertEquals(403, status(() -> reg.register("provider-two", card(TaskMarketTest.P2, List.of(2)), TaskMarketTest.P1)));
        Registries.AgentCard c = reg.register("provider-one", card(TaskMarketTest.P1, List.of(3, 2)), TaskMarketTest.P1);
        assertEquals(List.of(2, 3), c.tiers());
        assertEquals("provider-one", reg.cardOf(TaskMarketTest.P1).agentId());
        // the same workload cannot take a second agent id, and an agent id cannot move to another workload
        assertEquals(409, status(() -> reg.register("provider-one-b", card(TaskMarketTest.P1, List.of(2)), TaskMarketTest.P1)));
        assertEquals(409, status(() -> reg.register("provider-one", card(TaskMarketTest.P2, List.of(2)), TaskMarketTest.P2)));
        // shape
        assertEquals(422, status(() -> reg.register("x", card(TaskMarketTest.P2, List.of(2)), null)));
        assertEquals(422, status(() -> reg.register("provider-two", card(TaskMarketTest.P2, List.of(5)), null)));
        assertEquals(422, status(() -> reg.register("provider-two", card(TaskMarketTest.P2, List.of(2, 2)), null)));
        assertEquals(422, status(() -> reg.register("provider-two", new Registries.AgentCard(null, TaskMarketTest.P2, PLATFORM,
                "http://p.difme.local/mcp", null, List.of(2), null, 0), null)));
        assertEquals(422, status(() -> reg.register("provider-two", new Registries.AgentCard(null, TaskMarketTest.P2, "did:key:z6M",
                "https://p.difme.local/mcp", null, List.of(2), null, 0), null)));
        assertEquals(404, status(() -> reg.agent("nobody")));
        assertNull(reg.cardOf(TaskMarketTest.P2));
    }

    /** Reputation moves only with money: settled, slashed, or funded-and-abandoned; reviews only by the paying buyer. */
    @Test
    void reputationIsFedByTheJobMachineAndOnlyTheBuyerOfAClosedTaskReviews() throws Exception {
        TaskMarketTest fx = new TaskMarketTest();
        Registries reg = new Registries(fx.now::get, 100_000);
        List<Registries.Validation> log = new ArrayList<>();
        TaskMarket m = new TaskMarket(fx.escrow, fx.keys::get, (r, eat) -> TaskMarketTest.fresh(fx.appraisal), fx.hooks, reg::score, fx.now::get, 1_000);
        m.listen(new TaskMarket.Listener() {
            public void saved(TaskMarket.Snapshot s) {}

            public void transitioned(TaskMarket.Transition t) {
                TaskMarket.View v = m.view(t.taskId());
                reg.outcome(t, v.maxFeeMinor(), v.collateralBondMinor());
            }

            public void validated(Registries.Validation v) {
                reg.validated(v);
                log.add(v);
            }
        });
        assertEquals(Reputation.PRIOR_UNVERIFIED, reg.score(TaskMarketTest.P2));

        // settled: P2 (the cheaper bid wins) gains, by the value-weighted EWMA
        TaskMarket.View v = fx.submitted(m, 1, null);
        assertEquals(422, status(() -> reg.review(m.view(v.taskId()), TaskMarketTest.BUYER, TaskMarketTest.BUYER, 101)));
        assertEquals(409, status(() -> reg.review(m.view(v.taskId()), TaskMarketTest.BUYER, TaskMarketTest.BUYER, 90)));   // not closed yet
        fx.appraisal = new TaskMarket.Appraisal(false, Map.of(), "EAT not affirming");
        assertEquals(403, status(() -> m.receipt(v.taskId(), "jws-0", "eat")));
        fx.appraisal = new TaskMarket.Appraisal(true, fx.receipt(v, "affirmed", 60_000L), null);
        m.receipt(v.taskId(), "jws-1", "eat");
        double afterSettle = reg.score(TaskMarketTest.P2);
        assertEquals(Reputation.update(80, 100, 60_000, 100_000, Registries.ALPHA), afterSettle, 1e-9);
        assertEquals(1, reg.standing(TaskMarketTest.P2).jobs());
        assertEquals(Reputation.PRIOR_UNVERIFIED, reg.score(TaskMarketTest.P1));   // lost the auction: untouched

        // validation log: the refused receipt and the accepted one, with their hashes
        List<Registries.Validation> vs = reg.validations(v.taskId());
        assertEquals(2, vs.size());
        assertEquals("refused", vs.get(0).outcome());
        assertTrue(vs.get(0).reason().contains("not affirming"));
        assertEquals("accepted", vs.get(1).outcome());
        assertEquals(TaskMarket.b64(TaskMarket.sha256("jws-1")), vs.get(1).receiptSha256());
        m.receipt(v.taskId(), "jws-1", "eat");   // the same receipt again: logged as a replay, nothing moves
        assertEquals("replayed", reg.validations(v.taskId()).get(2).outcome());
        assertEquals(afterSettle, reg.score(TaskMarketTest.P2), 1e-9);

        // review: only the buyer, once, never about itself; weighted by the reviewer's standing (prior 80 → 0.8)
        TaskMarket.View closed = m.view(v.taskId());
        assertEquals(403, status(() -> reg.review(closed, TaskMarketTest.BUYER, TaskMarketTest.P1, 0)));
        Registries.Standing s = reg.review(closed, TaskMarketTest.BUYER, TaskMarketTest.BUYER, 40);
        assertEquals(Reputation.update(afterSettle, 40, 60_000, 100_000, Registries.ALPHA * 0.8), s.score(), 1e-9);
        assertEquals(409, status(() -> reg.review(closed, TaskMarketTest.BUYER, TaskMarketTest.BUYER, 40)));
        TaskMarket.View self = new TaskMarket.View(closed.taskId() + "x", TaskMarket.State.COMPLETED, closed.specDigest(), TaskMarketTest.BUYER, 1L,
                closed.maxFeeMinor(), closed.collateralBondMinor(), 1, 0, 0, null, closed.expiresAt(), null, List.of());
        assertEquals(403, status(() -> reg.review(self, TaskMarketTest.BUYER, TaskMarketTest.BUYER, 100)));

        // slashed: score 0 weighted by fee + bond (the fast drop), one slash
        fx.balance.put(TaskMarketTest.BUYER, fx.balance.get(TaskMarketTest.BUYER) + TaskMarketTest.FEE);
        fx.mandate++;
        double before = reg.score(TaskMarketTest.P2);
        TaskMarket.View w = fx.submitted(m, 2, null);
        Map<String, Object> slash = new java.util.HashMap<>(fx.receipt(w, "counterexample", null));
        slash.put("receipt_id", TaskMarketTest.uuid7(7001));
        fx.appraisal = new TaskMarket.Appraisal(true, slash, null);
        m.receipt(w.taskId(), "jws-2", "eat");
        assertEquals(Reputation.update(before, 0, TaskMarketTest.FEE + TaskMarketTest.BOND, 100_000, Registries.ALPHA), reg.score(TaskMarketTest.P2), 1e-9);
        assertEquals(1, reg.standing(TaskMarketTest.P2).slashes());

        // funded and abandoned: expiry from FUNDED counts against the provider; expiry from OPEN touches nobody
        fx.balance.put(TaskMarketTest.BUYER, fx.balance.get(TaskMarketTest.BUYER) + TaskMarketTest.FEE);
        fx.mandate++;
        TaskMarket.View x = fx.awarded(m, 3, null);
        m.fund(x.taskId(), TaskMarketTest.FEE, x.specDigest(), TaskMarketTest.P2);
        double beforeExpiry = reg.score(TaskMarketTest.P2);
        long jobs = reg.standing(TaskMarketTest.P2).jobs();
        fx.now.addAndGet(3_700_000);
        m.expire(x.taskId());
        assertTrue(reg.score(TaskMarketTest.P2) < beforeExpiry);
        assertEquals(jobs + 1, reg.standing(TaskMarketTest.P2).jobs());
    }
}
