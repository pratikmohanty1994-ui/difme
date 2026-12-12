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

/**
 * Translator 1: the template's formula, operator for operator, as an SMT-LIB 2.6 term. Its output is what the TaskSpec
 * carries in {@code verification.formal_constraints}, so a provider and the verifier read the constraints in the shape
 * the template author wrote them.
 */
public final class Direct implements Translator {
    @Override
    public String name() { return "direct"; }

    @Override
    public String translate(Formula f) {
        StringBuilder b = new StringBuilder();
        formula(f, b);
        return b.toString();
    }

    private static void formula(Formula f, StringBuilder b) {
        switch (f) {
            case Cmp c -> {
                String op = switch (c.rel()) {
                    case LE -> "<=";
                    case LT -> "<";
                    case GE -> ">=";
                    case GT -> ">";
                    case EQ, NE -> "=";
                };
                if (c.rel() == Expr.Rel.NE) b.append("(not ");
                b.append('(').append(op).append(' ');
                term(c.left(), b);
                b.append(' ');
                term(c.right(), b);
                b.append(')');
                if (c.rel() == Expr.Rel.NE) b.append(')');
            }
            case And a -> nary("and", a.parts(), b);
            case Or o -> nary("or", o.parts(), b);
            case Not n -> {
                b.append("(not ");
                formula(n.part(), b);
                b.append(')');
            }
            case Implies i -> {
                b.append("(=> ");
                formula(i.premise(), b);
                b.append(' ');
                formula(i.conclusion(), b);
                b.append(')');
            }
        }
    }

    private static void nary(String op, java.util.List<Formula> parts, StringBuilder b) {
        b.append('(').append(op);
        for (Formula p : parts) {
            b.append(' ');
            formula(p, b);
        }
        b.append(')');
    }

    private static void term(Term t, StringBuilder b) {
        switch (t) {
            case Var v -> b.append(v.name());
            case Const c -> b.append(Translator.literal(c.value()));
            case Add a -> {
                b.append("(+");
                for (Term x : a.terms()) {
                    b.append(' ');
                    term(x, b);
                }
                b.append(')');
            }
            case Sub s -> {
                b.append("(- ");
                term(s.left(), b);
                b.append(' ');
                term(s.right(), b);
                b.append(')');
            }
            case Neg n -> {
                b.append("(- ");
                term(n.term(), b);
                b.append(')');
            }
            case Mul m -> {
                b.append("(* ").append(Translator.literal(m.factor())).append(' ');
                term(m.term(), b);
                b.append(')');
            }
        }
    }
}
