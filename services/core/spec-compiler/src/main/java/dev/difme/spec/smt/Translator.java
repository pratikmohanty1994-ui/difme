package dev.difme.spec.smt;

import dev.difme.spec.expr.Expr.Formula;

/** One way of turning a template formula into an SMT-LIB term. The audit requires two, written separately, to agree. */
public interface Translator {
    String name();

    /** An SMT-LIB 2.6 term of sort Bool over the template's Int constants. */
    String translate(Formula f);

    /** An integer as an SMT-LIB term: numerals are non-negative, so a negative value is {@code (- n)}. */
    static String literal(long v) {
        String s = Long.toString(v);
        return v < 0 ? "(- " + s.substring(1) + ")" : s;
    }
}
