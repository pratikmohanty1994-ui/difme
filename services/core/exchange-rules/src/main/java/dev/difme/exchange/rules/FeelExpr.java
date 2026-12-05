package dev.difme.exchange.rules;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A compiled FEEL expression from the small subset buying partners use in custom-rule fields (e.g. {@code hour < 6},
 * {@code discountPct - yieldPct * (1 - discountPct / 100)}): number, string and boolean literals, attribute names,
 * unary minus, {@code + - * /}, {@code < <= > >= = !=}, {@code and}, {@code or} and parentheses. Numbers are decimals
 * with FEEL's precision (DECIMAL128), so results at a rule's boundary match the engine's.
 *
 * <p>{@link #compile} returns null for anything else (function calls, if/then/else, ranges, ...). {@link #eval}
 * returns {@link #UNKNOWN} whenever FEEL would produce null or the types don't line up (a null attribute, division by
 * zero, comparing a number with a string); callers then let the engine decide, so FEEL's null rules stay the engine's.
 */
final class FeelExpr {
    static final Object UNKNOWN = new Object();
    private static final MathContext MC = MathContext.DECIMAL128;

    interface Node {
        Object eval(Map<String, Object> vars);
    }

    private final Node root;

    private FeelExpr(Node root) {
        this.root = root;
    }

    Object eval(Map<String, Object> vars) {
        return root.eval(vars);
    }

    static FeelExpr compile(String text) {
        try {
            Parser p = new Parser(tokens(text));
            Node n = p.or();
            if (p.i != p.t.size()) return null;
            return new FeelExpr(n);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** A value as FEEL sees it: numbers become decimals; anything else unsupported is UNKNOWN. */
    static Object feel(Object v) {
        if (v == null) return UNKNOWN;
        if (v instanceof BigDecimal d) return d;
        if (v instanceof Integer || v instanceof Long || v instanceof Short || v instanceof Byte) return BigDecimal.valueOf(((Number) v).longValue());
        if (v instanceof Double || v instanceof Float) {
            double d = ((Number) v).doubleValue();
            return Double.isFinite(d) ? BigDecimal.valueOf(d) : UNKNOWN;
        }
        if (v instanceof String || v instanceof Boolean) return v;
        return UNKNOWN;
    }

    private static List<String> tokens(String s) {
        List<String> out = new ArrayList<>();
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) { i++; continue; }
            if (Character.isDigit(c) || (c == '.' && i + 1 < s.length() && Character.isDigit(s.charAt(i + 1)))) {
                int j = i;
                while (j < s.length() && (Character.isDigit(s.charAt(j)) || s.charAt(j) == '.')) j++;
                out.add(s.substring(i, j));
                i = j;
            } else if (Character.isLetter(c) || c == '_') {
                int j = i;
                while (j < s.length() && (Character.isLetterOrDigit(s.charAt(j)) || s.charAt(j) == '_')) j++;
                out.add(s.substring(i, j));
                i = j;
            } else if (c == '"') {
                int j = s.indexOf('"', i + 1);
                if (j < 0 || s.substring(i + 1, j).contains("\\")) throw new IllegalArgumentException("string");
                out.add(s.substring(i, j + 1));
                i = j + 1;
            } else if (s.startsWith("<=", i) || s.startsWith(">=", i) || s.startsWith("!=", i)) {
                out.add(s.substring(i, i + 2));
                i += 2;
            } else if ("+-*/<>=()".indexOf(c) >= 0) {
                if (c == '*' && i + 1 < s.length() && s.charAt(i + 1) == '*') throw new IllegalArgumentException("power");
                out.add(String.valueOf(c));
                i++;
            } else {
                throw new IllegalArgumentException("token " + c);
            }
        }
        return out;
    }

    private static final class Parser {
        final List<String> t;
        int i;

        Parser(List<String> t) {
            this.t = t;
        }

        String peek() {
            return i < t.size() ? t.get(i) : "";
        }

        boolean eat(String s) {
            if (peek().equals(s)) { i++; return true; }
            return false;
        }

        Node or() {
            Node l = and();
            while (eat("or")) {
                Node a = l, b = and();
                l = v -> logic(a.eval(v), b.eval(v), false);
            }
            return l;
        }

        Node and() {
            Node l = cmp();
            while (eat("and")) {
                Node a = l, b = cmp();
                l = v -> logic(a.eval(v), b.eval(v), true);
            }
            return l;
        }

        Node cmp() {
            Node l = add();
            String op = peek();
            if (List.of("<", "<=", ">", ">=", "=", "!=").contains(op)) {
                i++;
                Node a = l, b = add();
                return v -> compare(op, a.eval(v), b.eval(v));
            }
            return l;
        }

        Node add() {
            Node l = mul();
            while (peek().equals("+") || peek().equals("-")) {
                String op = t.get(i++);
                Node a = l, b = mul();
                l = v -> arith(op, a.eval(v), b.eval(v));
            }
            return l;
        }

        Node mul() {
            Node l = unary();
            while (peek().equals("*") || peek().equals("/")) {
                String op = t.get(i++);
                Node a = l, b = unary();
                l = v -> arith(op, a.eval(v), b.eval(v));
            }
            return l;
        }

        Node unary() {
            if (eat("-")) {
                Node a = unary();
                return v -> a.eval(v) instanceof BigDecimal d ? d.negate(MC) : UNKNOWN;
            }
            return primary();
        }

        Node primary() {
            String tok = peek();
            if (tok.isEmpty()) throw new IllegalArgumentException("end");
            i++;
            if (tok.equals("(")) {
                Node n = or();
                if (!eat(")")) throw new IllegalArgumentException(")");
                return n;
            }
            if (Character.isDigit(tok.charAt(0)) || tok.charAt(0) == '.') {
                BigDecimal d = new BigDecimal(tok);
                return v -> d;
            }
            if (tok.charAt(0) == '"') {
                String s = tok.substring(1, tok.length() - 1);
                return v -> s;
            }
            if (tok.equals("true") || tok.equals("false")) {
                Boolean b = Boolean.valueOf(tok);
                return v -> b;
            }
            if (Character.isLetter(tok.charAt(0)) || tok.charAt(0) == '_') {
                if (CustomRulesWords.KEYWORDS.contains(tok) || peek().equals("(")) throw new IllegalArgumentException("keyword or call");
                return v -> feel(v.get(tok));
            }
            throw new IllegalArgumentException("unexpected " + tok);
        }
    }

    private static Object logic(Object a, Object b, boolean and) {
        if (!(a instanceof Boolean x) || !(b instanceof Boolean y)) return UNKNOWN;
        return and ? x && y : x || y;
    }

    private static Object arith(String op, Object a, Object b) {
        if (!(a instanceof BigDecimal x) || !(b instanceof BigDecimal y)) return UNKNOWN;
        return switch (op) {
            case "+" -> x.add(y, MC);
            case "-" -> x.subtract(y, MC);
            case "*" -> x.multiply(y, MC);
            default -> y.signum() == 0 ? UNKNOWN : x.divide(y, MC);
        };
    }

    static Object compare(String op, Object a, Object b) {
        int c;
        if (a instanceof BigDecimal x && b instanceof BigDecimal y) {
            c = x.compareTo(y);
        } else if (a instanceof String x && b instanceof String y) {
            c = x.compareTo(y);
        } else if (a instanceof Boolean x && b instanceof Boolean y && (op.equals("=") || op.equals("!="))) {
            c = x.equals(y) ? 0 : 1;
        } else {
            return UNKNOWN;
        }
        return switch (op) {
            case "<" -> c < 0;
            case "<=" -> c <= 0;
            case ">" -> c > 0;
            case ">=" -> c >= 0;
            case "=" -> c == 0;
            default -> c != 0;
        };
    }

    /** Words that are FEEL syntax, never attribute names. */
    static final class CustomRulesWords {
        static final java.util.Set<String> KEYWORDS = java.util.Set.of("and", "or", "not", "null", "if", "then", "else", "for",
                "in", "some", "every", "satisfies", "between", "instance", "of", "function", "external", "return");
    }
}
