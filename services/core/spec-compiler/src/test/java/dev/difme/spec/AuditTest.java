package dev.difme.spec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.difme.spec.audit.Audit;
import dev.difme.spec.expr.Expr;
import dev.difme.spec.pack.Packs;
import dev.difme.spec.pack.Template;
import dev.difme.spec.smt.Direct;
import dev.difme.spec.smt.Normal;
import dev.difme.spec.smt.Translator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The audit against the real solvers and checker, on the packaged templates. */
class AuditTest {
    static final Packs PACKS = Packs.load(List.of("account-open", "fr01-buy", "fr05-grow", "fr07-run"), AuditTest.class.getClassLoader());

    static Template template(String pack, String id) {
        return PACKS.pack(pack).orElseThrow().templates().get(id);
    }

    static Map<String, Long> allocation(long amount, long maxEquity, long minDebt, long minEach, long maxFee) {
        return Map.of("amount_minor", amount, "max_equity_pct", maxEquity, "min_debt_pct", minDebt, "min_each_minor", minEach, "max_fee_minor", maxFee);
    }

    static Audit audit() {
        return new Audit(Tools.solvers(), new Direct(), new Normal());
    }

    @Test
    void a_tight_allocation_is_clean_and_every_no_is_a_checked_proof() {
        Audit.Report r = audit().run(template("fr05-grow", "allocation-3").bind(allocation(1_000_000, 60, 20, 100_000, 5_000)), 10_000);
        assertTrue(r.clean(), r.findings().toString());
        assertTrue(r.agreement().holds());
        assertNotNull(r.agreement().proofSha256());
        assertTrue(r.withinMandate().holds());
        assertEquals(2, r.adversary().size());
        r.adversary().forEach(a -> assertTrue(a.holds(), a.toString()));
        Map<String, Long> m = r.example();
        assertEquals(1_000_000, m.get("equity_minor") + m.get("debt_minor") + m.get("gold_minor"));
        assertTrue(100 * m.get("equity_minor") <= 60 * 1_000_000L && 100 * m.get("debt_minor") >= 20 * 1_000_000L);
        assertTrue(m.get("fee_minor") <= 5_000);
        assertEquals("(set-logic QF_LIA)", r.formalConstraints().get(0));
        assertTrue(r.formalConstraints().contains("(declare-const equity_minor Int)"));
    }

    @Test
    void loose_bounds_give_counterexamples_that_satisfy_the_draft() {
        Audit.Report r = audit().run(template("fr05-grow", "allocation-3").bind(allocation(1_000_000, 100, 0, 0, 5_000)), 10_000);
        assertFalse(r.clean());
        assertEquals(List.of("all-in-one", "empty-class"), r.counterexamples().stream().map(Audit.Counterexample::id).toList());
        Map<String, Long> all = r.counterexamples().get(0).model();
        assertEquals(1_000_000, all.get("equity_minor") + all.get("debt_minor") + all.get("gold_minor"));
        assertTrue(all.get("equity_minor") == 1_000_000 || all.get("debt_minor") == 1_000_000 || all.get("gold_minor") == 1_000_000);
        Map<String, Long> empty = r.counterexamples().get(1).model();
        assertTrue(empty.get("equity_minor") == 0 || empty.get("debt_minor") == 0 || empty.get("gold_minor") == 0);
    }

    @Test
    void an_empty_spec_and_a_budget_over_the_mandate_are_refused() {
        // debt ≥ 80 % and the other two ≥ 30 % each cannot fit in 100 %
        Audit.Report empty = audit().run(template("fr05-grow", "allocation-3").bind(allocation(1_000_000, 60, 80, 300_000, 5_000)), 10_000);
        assertTrue(empty.findings().stream().anyMatch(f -> f.startsWith("unsatisfiable")), empty.findings().toString());

        Audit.Report over = audit().run(template("fr05-grow", "allocation-3").bind(allocation(1_000_000, 60, 20, 100_000, 50_000)), 10_000);
        assertTrue(over.findings().stream().anyMatch(f -> f.startsWith("budget:")), over.findings().toString());
        assertTrue(over.findings().stream().anyMatch(f -> f.startsWith("mandate:")), over.findings().toString());
        assertTrue(over.overMandate().get("fee_minor") > 10_000);
        assertFalse(over.withinMandate().holds());
    }

    @Test
    void the_schedule_adversary_depends_on_the_deadline() {
        Template t = template("fr07-run", "schedule-4");
        Map<String, Long> tight = Map.of("d1", 100L, "d2", 200L, "d3", 300L, "d4", 400L, "deadline_s", 500L, "max_fee_minor", 1_000L);
        Audit.Report r = audit().run(t.bind(tight), 1_000);
        assertTrue(r.clean(), r.findings().toString());
        Map<String, Long> m = r.example();
        long[] d = {100, 200, 300, 400};
        for (int i = 1; i <= 4; i++) assertTrue(m.get("s" + i) + d[i - 1] <= 500);
        for (int i = 1; i <= 4; i++)
            for (int j = i + 1; j <= 4; j++)
                assertTrue(!m.get("m" + i).equals(m.get("m" + j)) || m.get("s" + i) + d[i - 1] <= m.get("s" + j) || m.get("s" + j) + d[j - 1] <= m.get("s" + i));

        Map<String, Long> loose = new java.util.HashMap<>(tight);
        loose.put("deadline_s", 2_000L);
        Audit.Report l = audit().run(t.bind(loose), 1_000);
        assertEquals(List.of("one-machine"), l.counterexamples().stream().map(Audit.Counterexample::id).toList());
    }

    /** A translator that reads ≤ as < must be caught by the agreement check, with Z3's sat as the witness. */
    @Test
    void a_wrong_translator_is_caught() {
        Translator offByOne = new Translator() {
            final Normal n = new Normal();

            public String name() { return "off-by-one"; }

            public String translate(Expr.Formula f) {
                return n.translate(f).replace("(<= fee_minor ", "(< fee_minor ");
            }
        };
        Audit.Report r = new Audit(Tools.solvers(), new Direct(), offByOne)
                .run(template("fr05-grow", "allocation-3").bind(allocation(1_000_000, 60, 20, 100_000, 5_000)), 10_000);
        assertFalse(r.agreement().holds());
        assertFalse(r.agreement().z3Unsat());
        assertTrue(r.findings().get(0).startsWith("translators:"), r.findings().toString());
    }
}
