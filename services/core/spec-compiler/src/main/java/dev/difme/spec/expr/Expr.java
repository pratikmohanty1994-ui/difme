package dev.difme.spec.expr;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The constraint language of a pack template: linear integer arithmetic (QF_LIA) over the template's deliverable
 * variables, with the principal's parameters as constants. A template writes it as JSON, for example
 * {@code {"le": [{"var": "fee_minor"}, {"param": "max_fee_minor"}]}}.
 *
 * <p>Terms: {@code var}, {@code param}, {@code const} (an integer), {@code add} (two or more), {@code sub} (two),
 * {@code neg}, {@code mul} (two, of which at most one mentions a variable, so the product stays linear).
 * Formulas: {@code le lt ge gt eq ne} (two terms each), {@code and or} (two or more), {@code not}, {@code implies} (two).
 *
 * <p>Parsing substitutes the parameters, so what the translators see has variables and integer constants only. A
 * template that is not linear, names an unknown variable or parameter, or is larger than {@link #MAX_NODES} is refused.
 */
public sealed interface Expr {
    int MAX_NODES = 4096;
    int MAX_DEPTH = 32;
    /** Names of variables and parameters: valid SMT-LIB simple symbols, never a reserved word or a theory symbol. */
    Pattern NAME = Pattern.compile("[a-z][a-z0-9_]{0,31}");
    Set<String> RESERVED = Set.of("and", "or", "not", "xor", "ite", "let", "true", "false", "distinct", "assert", "exists", "forall",
            "match", "par", "as", "abs", "div", "mod", "to_real", "to_int", "is_int");

    // ---- terms --------------------------------------------------------------------------------------------------
    sealed interface Term extends Expr {}

    record Var(String name) implements Term {}

    record Const(long value) implements Term {}

    record Add(List<Term> terms) implements Term {}

    record Sub(Term left, Term right) implements Term {}

    record Neg(Term term) implements Term {}

    /** {@code factor} is a constant after parameter substitution; {@code term} may mention variables. */
    record Mul(long factor, Term term) implements Term {}

    // ---- formulas -----------------------------------------------------------------------------------------------
    sealed interface Formula extends Expr {}

    enum Rel { LE, LT, GE, GT, EQ, NE }

    record Cmp(Rel rel, Term left, Term right) implements Formula {}

    record And(List<Formula> parts) implements Formula {}

    record Or(List<Formula> parts) implements Formula {}

    record Not(Formula part) implements Formula {}

    record Implies(Formula premise, Formula conclusion) implements Formula {}

    /** A template defect, or a parameter outside its declared range. */
    final class Invalid extends RuntimeException {
        public Invalid(String m) { super(m); }
    }

    static boolean validName(String n) {
        return n != null && NAME.matcher(n).matches() && !RESERVED.contains(n);
    }

    /** Parses one formula; {@code vars} are the declared deliverables, {@code params} the principal's values. */
    static Formula formula(JsonNode n, Set<String> vars, Map<String, Long> params) {
        return new Parser(vars, params).formula(n, 0);
    }

    final class Parser {
        private final Set<String> vars;
        private final Map<String, Long> params;
        private int nodes;

        Parser(Set<String> vars, Map<String, Long> params) {
            this.vars = vars;
            this.params = params;
        }

        private String op(JsonNode n, int depth) {
            if (++nodes > MAX_NODES) throw new Invalid("expression larger than " + MAX_NODES + " nodes");
            if (depth > MAX_DEPTH) throw new Invalid("expression deeper than " + MAX_DEPTH);
            if (n == null || !n.isObject() || n.size() != 1) throw new Invalid("each node is an object with exactly one operator");
            return n.fieldNames().next();
        }

        private List<JsonNode> args(JsonNode n, String op, int min, int max) {
            JsonNode a = n.get(op);
            if (!a.isArray() || a.size() < min || a.size() > max)
                throw new Invalid(op + ": " + (min == max ? min + "" : min + " or more") + " arguments in an array");
            List<JsonNode> out = new ArrayList<>();
            a.forEach(out::add);
            return out;
        }

        Formula formula(JsonNode n, int depth) {
            String op = op(n, depth);
            return switch (op) {
                case "le", "lt", "ge", "gt", "eq", "ne" -> {
                    List<JsonNode> a = args(n, op, 2, 2);
                    yield new Cmp(Rel.valueOf(op.toUpperCase(java.util.Locale.ROOT)), term(a.get(0), depth + 1), term(a.get(1), depth + 1));
                }
                case "and", "or" -> {
                    List<Formula> parts = new ArrayList<>();
                    for (JsonNode p : args(n, op, 2, Integer.MAX_VALUE)) parts.add(formula(p, depth + 1));
                    yield op.equals("and") ? new And(List.copyOf(parts)) : new Or(List.copyOf(parts));
                }
                case "not" -> new Not(formula(n.get(op), depth + 1));
                case "implies" -> {
                    List<JsonNode> a = args(n, op, 2, 2);
                    yield new Implies(formula(a.get(0), depth + 1), formula(a.get(1), depth + 1));
                }
                default -> throw new Invalid("not a formula operator: " + op);
            };
        }

        Term term(JsonNode n, int depth) {
            String op = op(n, depth);
            JsonNode v = n.get(op);
            return switch (op) {
                case "var" -> {
                    if (!v.isTextual() || !vars.contains(v.textValue())) throw new Invalid("var: not a declared deliverable: " + v);
                    yield new Var(v.textValue());
                }
                case "param" -> {
                    if (!v.isTextual() || !params.containsKey(v.textValue())) throw new Invalid("param: not a declared parameter: " + v);
                    yield new Const(params.get(v.textValue()));
                }
                case "const" -> {
                    if (!v.isIntegralNumber() || !v.canConvertToLong()) throw new Invalid("const: a 64-bit integer");
                    yield new Const(v.longValue());
                }
                case "add" -> {
                    List<Term> ts = new ArrayList<>();
                    for (JsonNode t : args(n, op, 2, Integer.MAX_VALUE)) ts.add(term(t, depth + 1));
                    yield new Add(List.copyOf(ts));
                }
                case "sub" -> {
                    List<JsonNode> a = args(n, op, 2, 2);
                    yield new Sub(term(a.get(0), depth + 1), term(a.get(1), depth + 1));
                }
                case "neg" -> new Neg(term(v, depth + 1));
                case "mul" -> {
                    List<JsonNode> a = args(n, op, 2, 2);
                    Term l = term(a.get(0), depth + 1), r = term(a.get(1), depth + 1);
                    Long kl = constant(l), kr = constant(r);
                    if (kl != null && kr != null) yield new Const(constant(new Mul(kl, r))); // overflow is refused here
                    if (kl != null) yield new Mul(kl, r);
                    if (kr != null) yield new Mul(kr, l);
                    throw new Invalid("mul: one factor must be free of variables (linear arithmetic only)");
                }
                default -> throw new Invalid("not a term operator: " + op);
            };
        }
    }

    /** The value of a variable-free term, or null when it mentions a variable. Overflow is a template defect. */
    static Long constant(Term t) {
        try {
            return switch (t) {
                case Var v -> null;
                case Const c -> c.value();
                case Add a -> {
                    long s = 0;
                    for (Term x : a.terms()) {
                        Long k = constant(x);
                        if (k == null) yield null;
                        s = Math.addExact(s, k);
                    }
                    yield s;
                }
                case Sub s -> {
                    Long l = constant(s.left()), r = constant(s.right());
                    yield l == null || r == null ? null : Math.subtractExact(l, r);
                }
                case Neg n -> {
                    Long k = constant(n.term());
                    yield k == null ? null : Math.negateExact(k);
                }
                case Mul m -> {
                    Long k = constant(m.term());
                    yield k == null ? null : Math.multiplyExact(m.factor(), k);
                }
            };
        } catch (ArithmeticException e) {
            throw new Invalid("integer overflow in a constant");
        }
    }
}
