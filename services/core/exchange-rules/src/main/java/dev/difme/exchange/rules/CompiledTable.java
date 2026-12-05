package dev.difme.exchange.rules;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A DMN decision table compiled to plain Java for the bid path (ADR-032, NFR-02: < 100 µs per bid including
 * admission). The DMN file stays the source of truth and Fluxnova stays the authoring tool; this only replaces the
 * general FEEL interpreter for tables that use the simple subset the packs use:
 *
 * <ul>
 *   <li>input expressions: a plain variable name;</li>
 *   <li>input entries: {@code -}; a string literal or a list of them; {@code not(...)} of those; {@code true} /
 *       {@code false}; {@code <, <=, >, >=} or a bare value against a number literal or a variable;</li>
 *   <li>outputs: string literals; hit policy COLLECT.</li>
 * </ul>
 *
 * {@link #compile} returns null for anything else, and {@link #evaluate} returns null when a value it needs is null or
 * of an unexpected type (FEEL's null semantics are left to the engine). In both cases the caller uses the engine, so
 * the compiled path never decides differently from it ({@code CompiledTableTest} checks that on random inputs).
 */
final class CompiledTable {
    private static final Pattern DECISION = Pattern.compile("<decision\\s[^>]*id=\"([^\"]+)\"(.*?)</decision>", Pattern.DOTALL);
    private static final Pattern TABLE = Pattern.compile("<decisionTable([^>]*)>(.*?)</decisionTable>", Pattern.DOTALL);
    private static final Pattern INPUT_EXPR = Pattern.compile("<inputExpression([^>]*)>\\s*<text>(.*?)</text>", Pattern.DOTALL);
    private static final Pattern OUTPUT = Pattern.compile("<output\\s([^>]*)/?>");
    private static final Pattern RULE = Pattern.compile("<rule\\b[^>]*>(.*?)</rule>", Pattern.DOTALL);
    private static final Pattern IN_ENTRY = Pattern.compile("<inputEntry[^>]*>\\s*<text>(.*?)</text>", Pattern.DOTALL);
    private static final Pattern OUT_ENTRY = Pattern.compile("<outputEntry[^>]*>\\s*<text>(.*?)</text>", Pattern.DOTALL);
    private static final Pattern ATTR = Pattern.compile("(\\w+)=\"([^\"]*)\"");
    private static final Pattern IDENT = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern NUMBER = Pattern.compile("-?\\d+(\\.\\d+)?");
    private static final Pattern STRING = Pattern.compile("\"([^\"\\\\]*)\"");
    private static final Pattern CMP = Pattern.compile("(<=|>=|<|>)\\s*(.+)");

    /** One cell's test against its column's value; null result = can't decide here (use the engine). */
    private interface Test {
        Boolean test(Object value, Map<String, Object> vars);
    }

    private static final Test ANY = (v, vars) -> Boolean.TRUE;

    private final String[] columns;
    private final Test[][] rules;
    private final Finding[] outputs;

    private CompiledTable(String[] columns, Test[][] rules, Finding[] outputs) {
        this.columns = columns;
        this.rules = rules;
        this.outputs = outputs;
    }

    /** Compiles every decision in {@code xml} that fits the subset; the others are left out. */
    static Map<String, CompiledTable> compileAll(String xml) {
        Map<String, CompiledTable> out = new java.util.HashMap<>();
        Matcher d = DECISION.matcher(xml);
        while (d.find()) {
            CompiledTable t = compile(d.group(2));
            if (t != null) out.put(d.group(1), t);
        }
        return out;
    }

    static CompiledTable compile(String decisionBody) {
        Matcher tm = TABLE.matcher(decisionBody);
        if (!tm.find()) return null;
        Map<String, String> tableAttrs = attrs(tm.group(1));
        String hit = tableAttrs.getOrDefault("hitPolicy", "UNIQUE");
        if (!"COLLECT".equals(hit) || tableAttrs.containsKey("aggregation")) return null;
        String body = tm.group(2);
        List<String> columns = new ArrayList<>();
        List<String> types = new ArrayList<>();
        Matcher ie = INPUT_EXPR.matcher(body);
        while (ie.find()) {
            Map<String, String> a = attrs(ie.group(1));
            if (a.containsKey("expressionLanguage")) return null;
            String name = unescape(ie.group(2)).trim();
            if (!IDENT.matcher(name).matches()) return null;
            columns.add(name);
            types.add(a.getOrDefault("typeRef", ""));
        }
        List<String> outputNames = new ArrayList<>();
        Matcher om = OUTPUT.matcher(body);
        while (om.find()) outputNames.add(attrs(om.group(1)).get("name"));
        if (!outputNames.equals(List.of("code", "severity", "message"))) return null;
        List<Test[]> rules = new ArrayList<>();
        List<Finding> outs = new ArrayList<>();
        Matcher rm = RULE.matcher(body);
        while (rm.find()) {
            String rule = rm.group(1);
            if (rule.contains("expressionLanguage")) return null;
            List<Test> cells = new ArrayList<>();
            Matcher en = IN_ENTRY.matcher(rule);
            while (en.find()) {
                int col = cells.size();
                if (col >= columns.size()) return null;
                Test t = cell(unescape(en.group(1)).trim(), types.get(col));
                if (t == null) return null;
                cells.add(t);
            }
            if (cells.size() != columns.size()) return null;
            List<String> o = new ArrayList<>();
            Matcher on = OUT_ENTRY.matcher(rule);
            while (on.find()) {
                Matcher s = STRING.matcher(unescape(on.group(1)).trim());
                if (!s.matches()) return null;
                o.add(s.group(1));
            }
            if (o.size() != 3) return null;
            Finding.Severity sev;
            try {
                sev = Finding.Severity.valueOf(o.get(1));
            } catch (IllegalArgumentException e) {
                return null;
            }
            rules.add(cells.toArray(Test[]::new));
            outs.add(new Finding(o.get(0), sev, o.get(2)));
        }
        if (rules.isEmpty()) return null;
        return new CompiledTable(columns.toArray(String[]::new), rules.toArray(Test[][]::new), outs.toArray(Finding[]::new));
    }

    /** Matched rows in table order, or null when the engine has to decide. */
    List<Finding> evaluate(Map<String, Object> vars) {
        Object[] values = new Object[columns.length];
        for (int c = 0; c < columns.length; c++) values[c] = vars.get(columns[c]);
        List<Finding> found = null;
        for (int r = 0; r < rules.length; r++) {
            Test[] row = rules[r];
            boolean match = true;
            for (int c = 0; c < row.length && match; c++) {
                if (row[c] == ANY) continue;
                Boolean b = row[c].test(values[c], vars);
                if (b == null) return null;
                match = b;
            }
            if (match) {
                if (found == null) found = new ArrayList<>(2);
                found.add(outputs[r]);
            }
        }
        return found == null ? List.of() : found;
    }

    private static Test cell(String text, String type) {
        if (text.isEmpty() || text.equals("-")) return ANY;
        if (text.startsWith("not(") && text.endsWith(")")) {
            List<String> strings = strings(text.substring(4, text.length() - 1));
            if (strings == null) return null;
            return (v, vars) -> v instanceof String s ? !strings.contains(s) : null;
        }
        List<String> strings = strings(text);
        if (strings != null) return (v, vars) -> v instanceof String s ? strings.contains(s) : null;
        if (text.equals("true") || text.equals("false")) {
            boolean want = Boolean.parseBoolean(text);
            return (v, vars) -> v instanceof Boolean b ? b == want : null;
        }
        if (!type.isEmpty() && !type.equals("number") && !type.equals("integer") && !type.equals("double") && !type.equals("long")) {
            return null;
        }
        Matcher c = CMP.matcher(text);
        String op = "=";
        String operand = text;
        if (c.matches()) {
            op = c.group(1);
            operand = c.group(2).trim();
        }
        Operand right = operand(operand);
        if (right == null) return null;
        final String o = op;
        return (v, vars) -> {
            if (!(v instanceof Number left)) return null;
            Double r = right.value(vars);
            if (r == null) return null;
            double l = left.doubleValue();
            return switch (o) {
                case "<" -> l < r;
                case "<=" -> l <= r;
                case ">" -> l > r;
                case ">=" -> l >= r;
                default -> l == r;
            };
        };
    }

    private interface Operand {
        Double value(Map<String, Object> vars);
    }

    private static Operand operand(String s) {
        if (NUMBER.matcher(s).matches()) {
            double d = Double.parseDouble(s);
            return vars -> d;
        }
        if (IDENT.matcher(s).matches() && !s.equals("null")) {
            return vars -> vars.get(s) instanceof Number n ? n.doubleValue() : null;
        }
        return null;
    }

    /** {@code "a"} or {@code "a","b"}; null if the text is anything else. */
    private static List<String> strings(String text) {
        List<String> out = new ArrayList<>();
        for (String part : text.split(",", -1)) {
            Matcher m = STRING.matcher(part.trim());
            if (!m.matches()) return null;
            out.add(m.group(1));
        }
        return List.copyOf(out);
    }

    private static Map<String, String> attrs(String s) {
        Map<String, String> m = new java.util.HashMap<>();
        Matcher a = ATTR.matcher(s);
        while (a.find()) m.put(a.group(1), a.group(2));
        return m;
    }

    private static String unescape(String s) {
        return s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&");
    }
}
