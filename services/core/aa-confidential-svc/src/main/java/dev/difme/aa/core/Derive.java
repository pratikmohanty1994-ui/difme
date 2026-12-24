package dev.difme.aa.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.jose.Jwk;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * The processing vocabulary {@code aa-processing/1}. Each kind says what it reads and which transformations it makes, so a
 * consent that forbids one of them rules the kind out. Every output is an aggregate: none carries a transaction, a day or
 * the account's reference. Money is in integer minor units throughout.
 */
final class Derive {
    private Derive() {}

    private static final String BALANCE = "deposit.balance", TRANSACTIONS = "deposit.transactions";

    record Kind(List<String> scopes, List<String> transforms, Function<JsonNode, ObjectNode> of) {}

    static final Map<String, Kind> KINDS = Map.of(
            "income_summary", new Kind(List.of(TRANSACTIONS), List.of("aggregate"), Derive::income),
            "cashflow_summary", new Kind(List.of(TRANSACTIONS, BALANCE), List.of("aggregate"), Derive::cashflow),
            "spending_categories", new Kind(List.of(TRANSACTIONS), List.of("aggregate", "classify"), Derive::spending),
            "affordability_band", new Kind(List.of(TRANSACTIONS), List.of("aggregate", "score"), Derive::affordability));

    private static final class Month {
        long in, out;
    }

    private static TreeMap<String, Month> months(JsonNode d) {
        TreeMap<String, Month> m = new TreeMap<>();
        for (JsonNode t : d.path("transactions")) {
            Month x = m.computeIfAbsent(t.path("date").asText().substring(0, 7), k -> new Month());
            long a = t.path("amount_minor").asLong();
            if (t.path("type").asText().equals("CREDIT")) x.in = Math.addExact(x.in, a);
            else x.out = Math.addExact(x.out, a);
        }
        return m;
    }

    private static ObjectNode out(JsonNode d, int months) {
        return Jwk.JSON.createObjectNode().put("currency", d.path("currency").asText()).put("months", months);
    }

    private static ObjectNode income(JsonNode d) {
        TreeMap<String, Month> regular = new TreeMap<>();
        for (JsonNode t : d.path("transactions"))
            if (t.path("type").asText().equals("CREDIT") && t.path("category").asText().equals("salary")) {
                Month x = regular.computeIfAbsent(t.path("date").asText().substring(0, 7), k -> new Month());
                x.in = Math.addExact(x.in, t.path("amount_minor").asLong());
            }
        int n = months(d).size();
        return out(d, n).put("months_with_salary", regular.size()).put("average_salary_minor", n == 0 ? 0 : regular.values().stream().mapToLong(x -> x.in).sum() / n);
    }

    private static ObjectNode cashflow(JsonNode d) {
        TreeMap<String, Month> m = months(d);
        ObjectNode o = out(d, m.size());
        ArrayNode by = o.putArray("by_month");
        m.forEach((k, x) -> by.addObject().put("month", k).put("in_minor", x.in).put("out_minor", x.out));
        if (d.has("balance")) o.put("balance_minor", d.path("balance").path("amount_minor").asLong());
        return o;
    }

    private static ObjectNode spending(JsonNode d) {
        TreeMap<String, Long> by = new TreeMap<>();
        for (JsonNode t : d.path("transactions"))
            if (t.path("type").asText().equals("DEBIT")) by.merge(t.path("category").asText(), t.path("amount_minor").asLong(), Math::addExact);
        ObjectNode o = out(d, months(d).size()), c = o.putObject("spent_minor");
        by.forEach(c::put);
        return o;
    }

    /** What is left of an average month, and 40% of it as the most an instalment should take. */
    private static ObjectNode affordability(JsonNode d) {
        TreeMap<String, Month> m = months(d);
        long in = m.values().stream().mapToLong(x -> x.in).sum(), left = m.isEmpty() ? 0 : Math.max(0, (in - m.values().stream().mapToLong(x -> x.out).sum()) / m.size());
        long share = in == 0 ? 0 : left * m.size() * 100 / in;
        return out(d, m.size()).put("band", share >= 40 ? "high" : share >= 15 ? "medium" : "low").put("largest_instalment_minor", left * 2 / 5);
    }
}
