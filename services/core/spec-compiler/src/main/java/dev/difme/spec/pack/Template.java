package dev.difme.spec.pack;

import com.fasterxml.jackson.databind.JsonNode;
import dev.difme.spec.expr.Expr;
import dev.difme.spec.expr.Expr.Formula;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A market template of a pack ({@code verticals/<pack>/templates/<id>.json}): what the principal fills in
 * ({@code params}), what a provider's answer must give ({@code deliverables}, integers with bounds), the constraints
 * between them, the parameter that is the most the principal pays ({@code budget_param}) and the deliverable that is
 * the fee ({@code fee}), and the degenerate answers the adversary looks for. Tier 1, kernel {@code smt-model}: the
 * answer is a model of the constraints.
 */
public record Template(String pack, String id, String title, String version, Map<String, Range> params, Map<String, Range> deliverables,
                       JsonNode constraints, String budgetParam, String fee, List<Degenerate> degenerate) {
    public record Range(long min, long max, String description) {}

    public record Degenerate(String id, String description, JsonNode when) {}

    /** The template with the principal's values: bounds and constraints as formulas, parameters substituted. */
    public record Bound(Template template, Map<String, Long> params, List<Formula> constraints, List<Formula> degenerate) {}

    public static Template parse(String pack, JsonNode t) {
        String id = text(t, "id");
        if (!id.matches("[a-z0-9][a-z0-9-]{0,63}")) throw new Expr.Invalid("template id: lower-case letters, digits and hyphens");
        if (t.path("tier").asInt() != 1 || !"smt-model".equals(t.path("kernel").asText()))
            throw new Expr.Invalid(id + ": only Tier 1 smt-model templates are compiled");
        Map<String, Range> params = ranges(t.path("params"), id + ".params");
        Map<String, Range> deliverables = ranges(t.path("deliverables"), id + ".deliverables");
        for (String p : params.keySet()) if (deliverables.containsKey(p)) throw new Expr.Invalid(id + ": " + p + " is both a parameter and a deliverable");
        String budget = text(t, "budget_param"), fee = text(t, "fee");
        if (!params.containsKey(budget)) throw new Expr.Invalid(id + ": budget_param must name a parameter");
        if (!deliverables.containsKey(fee)) throw new Expr.Invalid(id + ": fee must name a deliverable");
        if (!t.path("constraints").isArray() || t.path("constraints").isEmpty()) throw new Expr.Invalid(id + ": constraints required");
        List<Degenerate> deg = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode d : t.path("degenerate")) {
            String did = text(d, "id");
            if (!seen.add(did)) throw new Expr.Invalid(id + ": degenerate id repeated: " + did);
            deg.add(new Degenerate(did, text(d, "description"), d.path("when")));
        }
        Template tpl = new Template(pack, id, text(t, "title"), text(t, "version"), params, deliverables, t.path("constraints"), budget, fee, List.copyOf(deg));
        // the formulas must parse with every parameter at its minimum: a template defect shows at load, not per request
        Map<String, Long> probe = new LinkedHashMap<>();
        params.forEach((k, r) -> probe.put(k, r.min()));
        tpl.bind(probe);
        return tpl;
    }

    /** Checks the principal's values and binds them; a missing, extra or out-of-range value is refused. */
    public Bound bind(Map<String, Long> values) {
        for (String k : values.keySet()) if (!params.containsKey(k)) throw new Expr.Invalid("params." + k + ": not a parameter of " + pack + "/" + id);
        for (Map.Entry<String, Range> p : params.entrySet()) {
            Long v = values.get(p.getKey());
            if (v == null) throw new Expr.Invalid("params." + p.getKey() + ": required (" + p.getValue().description() + ")");
            if (v < p.getValue().min() || v > p.getValue().max())
                throw new Expr.Invalid("params." + p.getKey() + ": between " + p.getValue().min() + " and " + p.getValue().max());
        }
        Set<String> vars = deliverables.keySet();
        List<Formula> cs = new ArrayList<>();
        // each deliverable's bounds come first, as ordinary constraints, so both translators and every check see them
        for (Map.Entry<String, Range> d : deliverables.entrySet()) {
            Expr.Var x = new Expr.Var(d.getKey());
            cs.add(new Expr.Cmp(Expr.Rel.GE, x, new Expr.Const(d.getValue().min())));
            cs.add(new Expr.Cmp(Expr.Rel.LE, x, new Expr.Const(d.getValue().max())));
        }
        for (JsonNode c : constraints) cs.add(Expr.formula(c, vars, values));
        List<Formula> ds = new ArrayList<>();
        for (Degenerate d : degenerate) ds.add(Expr.formula(d.when(), vars, values));
        return new Bound(this, Map.copyOf(values), List.copyOf(cs), List.copyOf(ds));
    }

    private static Map<String, Range> ranges(JsonNode n, String where) {
        if (!n.isObject() || n.isEmpty()) throw new Expr.Invalid(where + ": an object of named ranges");
        Map<String, Range> out = new LinkedHashMap<>();
        for (Iterator<Map.Entry<String, JsonNode>> it = n.fields(); it.hasNext();) {
            Map.Entry<String, JsonNode> e = it.next();
            if (!Expr.validName(e.getKey())) throw new Expr.Invalid(where + ": bad name " + e.getKey());
            JsonNode r = e.getValue();
            if (!r.path("min").canConvertToLong() || !r.path("max").canConvertToLong() || !r.path("min").isIntegralNumber()
                    || !r.path("max").isIntegralNumber() || r.path("min").longValue() > r.path("max").longValue())
                throw new Expr.Invalid(where + "." + e.getKey() + ": integer min ≤ max");
            out.put(e.getKey(), new Range(r.path("min").longValue(), r.path("max").longValue(), text(r, "description")));
        }
        return out;
    }

    private static String text(JsonNode n, String f) {
        JsonNode v = n.path(f);
        if (!v.isTextual() || v.textValue().isBlank()) throw new Expr.Invalid(f + ": a non-empty string");
        return v.textValue();
    }
}
