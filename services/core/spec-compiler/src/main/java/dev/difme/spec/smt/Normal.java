package dev.difme.spec.smt;

import dev.difme.spec.expr.Expr;
import dev.difme.spec.expr.Expr.Add;
import dev.difme.spec.expr.Expr.And;
import dev.difme.spec.expr.Expr.Cmp;
import dev.difme.spec.expr.Expr.Const;
import dev.difme.spec.expr.Expr.Formula;
import dev.difme.spec.expr.Expr.Implies;
import dev.difme.spec.expr.Expr.Mul;
import dev.difme.spec.expr.Expr.Neg;
import dev.difme.spec.expr.Expr.Not;
import dev.difme.spec.expr.Expr.Or;
import dev.difme.spec.expr.Expr.Sub;
import dev.difme.spec.expr.Expr.Term;
import dev.difme.spec.expr.Expr.Var;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Translator 2: negation normal form over linear atoms. Every comparison becomes {@code Σ cᵢ·xᵢ ≤ k} or
 * {@code Σ cᵢ·xᵢ = k} with the variables in name order and integer coefficients collected; strict and reversed
 * comparisons are rewritten over the integers ({@code a < b} is {@code a − b ≤ −1}); negations are pushed to the atoms
 * ({@code ¬(s ≤ k)} is {@code −s ≤ −k − 1}, {@code ¬(s = k)} is {@code s ≤ k − 1 ∨ −s ≤ −k − 1}); implications become
 * disjunctions; a comparison whose variables cancel is decided here. Nothing is shared with {@link Direct}: the two
 * agree only if both are right about the template's meaning, which the audit then proves.
 */
public final class Normal implements Translator {
    @Override
    public String name() { return "linear-nnf"; }

    @Override
    public String translate(Formula f) {
        return print(nnf(f, false));
    }

    // ---- linear forms -------------------------------------------------------------------------------------------

    /** {@code Σ coef[x]·x + k}, coefficients never zero. */
    private record Lin(TreeMap<String, Long> coef, long k) {
        static Lin of(Term t) {
            TreeMap<String, Long> c = new TreeMap<>();
            long k = collect(t, 1, c);
            c.values().removeIf(v -> v == 0);
            return new Lin(c, k);
        }

        private static long collect(Term t, long scale, Map<String, Long> c) {
            return switch (t) {
                case Var v -> {
                    c.merge(v.name(), scale, Math::addExact);
                    yield 0;
                }
                case Const n -> Math.multiplyExact(scale, n.value());
                case Add a -> {
                    long s = 0;
                    for (Term x : a.terms()) s = Math.addExact(s, collect(x, scale, c));
                    yield s;
                }
                case Sub s -> Math.addExact(collect(s.left(), scale, c), collect(s.right(), Math.negateExact(scale), c));
                case Neg n -> collect(n.term(), Math.negateExact(scale), c);
                case Mul m -> collect(m.term(), Math.multiplyExact(scale, m.factor()), c);
            };
        }

        Lin minus(Lin o) {
            TreeMap<String, Long> c = new TreeMap<>(coef);
            o.coef.forEach((x, v) -> c.merge(x, Math.negateExact(v), Math::addExact));
            c.values().removeIf(v -> v == 0);
            return new Lin(c, Math.subtractExact(k, o.k));
        }

        Lin negate() {
            TreeMap<String, Long> c = new TreeMap<>();
            coef.forEach((x, v) -> c.put(x, Math.negateExact(v)));
            return new Lin(c, Math.negateExact(k));
        }
    }

    // ---- normal form: atoms "sum <= bound" / "sum = bound", constants, and/or -----------------------------------

    private sealed interface N {}

    private record Le(TreeMap<String, Long> sum, long bound) implements N {}

    private record Eq(TreeMap<String, Long> sum, long bound) implements N {}

    private record Bool(boolean value) implements N {}

    private record Conj(List<N> parts) implements N {}

    private record Disj(List<N> parts) implements N {}

    private static N nnf(Formula f, boolean negated) {
        try {
            return switch (f) {
                case Cmp c -> atom(c, negated);
                case Not n -> nnf(n.part(), !negated);
                case And a -> junction(a.parts(), negated, !negated);
                case Or o -> junction(o.parts(), negated, negated);
                case Implies i -> {
                    // p ⇒ q is ¬p ∨ q; its negation is p ∧ ¬q
                    List<N> parts = List.of(nnf(i.premise(), !negated), nnf(i.conclusion(), negated));
                    yield negated ? new Conj(parts) : new Disj(parts);
                }
            };
        } catch (ArithmeticException e) {
            throw new Expr.Invalid("integer overflow while normalising");
        }
    }

    private static N junction(List<Formula> parts, boolean negated, boolean conjunction) {
        List<N> out = new ArrayList<>();
        for (Formula p : parts) out.add(nnf(p, negated));
        return conjunction ? new Conj(out) : new Disj(out);
    }

    /** {@code l rel r}, negated or not, as atoms over {@code s = l − r} (variables) and {@code b = −(constant part)}. */
    private static N atom(Cmp c, boolean negated) {
        Lin d = Lin.of(c.left()).minus(Lin.of(c.right()));   // l − r = s + k, so l rel r ⟺ s rel −k
        Expr.Rel rel = negated ? switch (c.rel()) {
            case LE -> Expr.Rel.GT;
            case LT -> Expr.Rel.GE;
            case GE -> Expr.Rel.LT;
            case GT -> Expr.Rel.LE;
            case EQ -> Expr.Rel.NE;
            case NE -> Expr.Rel.EQ;
        } : c.rel();
        long b = Math.negateExact(d.k());
        TreeMap<String, Long> s = d.coef();
        Lin neg = d.negate();
        return switch (rel) {
            case LE -> le(s, b);                                   // s ≤ b
            case LT -> le(s, Math.subtractExact(b, 1));            // s ≤ b − 1
            case GE -> le(neg.coef(), Math.negateExact(b));        // −s ≤ −b
            case GT -> le(neg.coef(), Math.subtractExact(Math.negateExact(b), 1));
            case EQ -> s.isEmpty() ? new Bool(b == 0) : new Eq(s, b);
            case NE -> new Disj(List.of(le(s, Math.subtractExact(b, 1)), le(neg.coef(), Math.subtractExact(Math.negateExact(b), 1))));
        };
    }

    private static N le(TreeMap<String, Long> sum, long bound) {
        return sum.isEmpty() ? new Bool(0 <= bound) : new Le(sum, bound);
    }

    // ---- printing -----------------------------------------------------------------------------------------------

    private static String print(N n) {
        StringBuilder b = new StringBuilder();
        print(n, b);
        return b.toString();
    }

    private static void print(N n, StringBuilder b) {
        switch (n) {
            case Bool v -> b.append(v.value() ? "true" : "false");
            case Le a -> rel("<=", a.sum(), a.bound(), b);
            case Eq a -> rel("=", a.sum(), a.bound(), b);
            case Conj c -> list("and", c.parts(), b);
            case Disj d -> list("or", d.parts(), b);
        }
    }

    private static void list(String op, List<N> parts, StringBuilder b) {
        if (parts.size() == 1) {
            print(parts.get(0), b);
            return;
        }
        b.append('(').append(op);
        for (N p : parts) {
            b.append(' ');
            print(p, b);
        }
        b.append(')');
    }

    private static void rel(String op, TreeMap<String, Long> sum, long bound, StringBuilder b) {
        b.append('(').append(op).append(' ');
        if (sum.size() > 1) b.append("(+");
        for (Map.Entry<String, Long> e : sum.entrySet()) {
            if (sum.size() > 1) b.append(' ');
            if (e.getValue() == 1) b.append(e.getKey());
            else b.append("(* ").append(numeral(e.getValue())).append(' ').append(e.getKey()).append(')');
        }
        if (sum.size() > 1) b.append(')');
        b.append(' ').append(numeral(bound)).append(')');
    }

    /** SMT-LIB numerals are non-negative; a negative integer is the unary minus of one. */
    private static String numeral(long v) {
        if (v >= 0) return String.valueOf(v);
        return "(- " + (v == Long.MIN_VALUE ? "9223372036854775808" : String.valueOf(-v)) + ")";
    }
}
