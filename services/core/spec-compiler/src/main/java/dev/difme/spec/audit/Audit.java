package dev.difme.spec.audit;

import dev.difme.spec.expr.Expr.Formula;
import dev.difme.spec.pack.Template;
import dev.difme.spec.smt.Solvers;
import dev.difme.spec.smt.Solvers.Answer;
import dev.difme.spec.smt.Translator;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * The adversarial audit of a bound template (ADR-037 §3). Every "no" below is an unsat answer that Z3 gives and a cvc5
 * proof checked by Ethos confirms; every "yes" is a Z3 model, shown to the principal.
 * <ol>
 *   <li><b>Agreement.</b> The two translators' terms are equivalent, constraint by constraint: no assignment makes any
 *       pair differ.</li>
 *   <li><b>Satisfiable.</b> Some answer meets every constraint (an empty spec could never be fulfilled); the model is
 *       an example of a valid answer.</li>
 *   <li><b>Within the mandate.</b> No answer has a fee above the mandate's headroom, min(max order, cap − spent), and
 *       the budget the principal names is within it too.</li>
 *   <li><b>Adversary.</b> For each degenerate answer the template names, no valid answer is degenerate; otherwise the
 *       model is a counterexample, and the principal tightens the parameters before signing.</li>
 * </ol>
 * Formal checks show consistency with the encoded spec, not that the spec is complete.
 */
public final class Audit {
    public static final String CAVEAT = "formal checks show consistency with the encoded spec, not that the spec is complete";

    public record TranslatorOutput(String name, List<String> assertions) {}

    public record Refutation(String claim, boolean z3Unsat, boolean proofChecked, String proofSha256, String detail) {
        public boolean holds() { return z3Unsat && proofChecked; }
    }

    public record Counterexample(String id, String description, Map<String, Long> model) {}

    public record Report(List<String> formalConstraints, List<TranslatorOutput> translators, Refutation agreement, Map<String, Long> example,
                         long headroomMinor, Refutation withinMandate, Map<String, Long> overMandate, List<Refutation> adversary,
                         List<Counterexample> counterexamples, List<String> findings) {
        /** Every check passed: the draft may be shown for signing. */
        public boolean clean() { return findings.isEmpty(); }
    }

    private final Solvers solvers;
    private final Translator first, second;

    public Audit(Solvers solvers, Translator first, Translator second) {
        if (first.name().equals(second.name())) throw new IllegalArgumentException("two different translators are required");
        this.solvers = solvers;
        this.first = first;
        this.second = second;
    }

    public Report run(Template.Bound b, long headroomMinor) {
        List<String> consts = List.copyOf(b.template().deliverables().keySet());
        StringBuilder header = new StringBuilder("(set-logic QF_LIA)\n");
        for (String c : consts) header.append("(declare-const ").append(c).append(" Int)\n");
        List<String> a = new ArrayList<>(), z = new ArrayList<>();
        for (Formula f : b.constraints()) {
            a.add(first.translate(f));
            z.add(second.translate(f));
        }
        List<String> findings = new ArrayList<>();
        List<String> formal = new ArrayList<>();
        formal.add("(set-logic QF_LIA)");
        for (String c : consts) formal.add("(declare-const " + c + " Int)");
        StringBuilder asserted = new StringBuilder(header);
        for (String t : a) {
            formal.add("(assert " + t + ")");
            asserted.append("(assert ").append(t).append(")\n");
        }

        // 1. agreement: (or (not (= a1 z1)) … ) is unsat
        List<String> differ = new ArrayList<>();
        for (int i = 0; i < a.size(); i++) differ.add("(not (= " + a.get(i) + " " + z.get(i) + "))");
        String some = differ.size() == 1 ? differ.get(0) : "(or " + String.join(" ", differ) + ")";
        Refutation agreement = refute("the translators agree on every constraint", header + "(assert " + some + ")\n", consts);
        if (!agreement.holds()) findings.add("translators: " + agreement.detail());

        // 2. satisfiable, with an example answer
        Solvers.Result sat = solvers.z3(asserted.toString(), consts);
        Map<String, Long> example = sat.answer() == Answer.SAT ? sat.model() : Map.of();
        if (sat.answer() == Answer.UNSAT) findings.add("unsatisfiable: no answer can meet these constraints; loosen the parameters");
        else if (sat.answer() == Answer.UNKNOWN) findings.add("satisfiability not decided: " + sat.detail());

        // 3. within the mandate
        long headroom = Math.max(0, headroomMinor);
        long budget = b.params().get(b.template().budgetParam());
        if (budget > headroom)
            findings.add("budget: " + b.template().budgetParam() + " " + budget + " is above the mandate's headroom " + headroom);
        String over = asserted + "(assert (> " + b.template().fee() + " " + Translator.literal(headroom) + "))\n";
        Refutation within = refute("no valid answer has a fee above the mandate's headroom", over, consts);
        Map<String, Long> overModel = Map.of();
        if (!within.holds()) {
            Solvers.Result o = solvers.z3(over, consts);
            if (o.answer() == Answer.SAT) {
                overModel = o.model();
                findings.add("mandate: a valid answer can charge " + o.model().get(b.template().fee()) + ", above the headroom " + headroom);
            } else findings.add("mandate: " + within.detail());
        }

        // 4. adversary
        List<Refutation> adversary = new ArrayList<>();
        List<Counterexample> counter = new ArrayList<>();
        for (int i = 0; i < b.degenerate().size(); i++) {
            Template.Degenerate d = b.template().degenerate().get(i);
            String script = asserted + "(assert " + first.translate(b.degenerate().get(i)) + ")\n";
            Solvers.Result r = solvers.z3(script, consts);
            if (r.answer() == Answer.SAT) {
                counter.add(new Counterexample(d.id(), d.description(), r.model()));
                findings.add("counterexample " + d.id() + ": " + d.description());
                adversary.add(new Refutation("no valid answer is degenerate: " + d.id(), false, false, null, "z3: sat (counterexample)"));
                continue;
            }
            Refutation ref = refute("no valid answer is degenerate: " + d.id(), script, consts);
            adversary.add(ref);
            if (!ref.holds()) findings.add("adversary " + d.id() + ": " + ref.detail());
        }
        return new Report(List.copyOf(formal), List.of(new TranslatorOutput(first.name(), List.copyOf(a)), new TranslatorOutput(second.name(), List.copyOf(z))),
                agreement, example, headroom, within, overModel, List.copyOf(adversary), List.copyOf(counter), List.copyOf(findings));
    }

    /** Z3 says unsat and Ethos accepts cvc5's proof of it. */
    private Refutation refute(String claim, String script, List<String> consts) {
        Solvers.Result r = solvers.z3(script, List.of());
        if (r.answer() != Answer.UNSAT) return new Refutation(claim, false, false, null, r.answer() == Answer.SAT ? "z3: sat" : r.detail());
        Solvers.Proof p = solvers.refute(script, consts);
        return new Refutation(claim, true, p.checked(), p.proof() == null ? null : sha256(p.proof()), p.detail());
    }

    static String sha256(String s) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
