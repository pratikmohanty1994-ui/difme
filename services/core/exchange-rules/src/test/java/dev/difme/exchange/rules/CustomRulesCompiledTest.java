package dev.difme.exchange.rules;

import static org.junit.jupiter.api.Assertions.*;

import dev.difme.exchange.rules.CustomRules.Action;
import dev.difme.exchange.rules.CustomRules.Field;
import dev.difme.exchange.rules.CustomRules.Rule;
import dev.difme.exchange.rules.CustomRules.Table;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Buying partners' custom rules run compiled on the bid path; they must decide exactly like the DMN engine. Random
 * tables over the field shapes partners use (plain attributes, arithmetic, comparisons, and/or) and random orders
 * (nulls, zero divisors, values on the boundaries) are evaluated both ways.
 */
class CustomRulesCompiledTest {
    record Shape(String type, String expr, List<String> tests) {}

    static final List<Shape> SHAPES = List.of(
            new Shape("number", "amount", List.of("> 9000", "<= 9000", "< 0", "9000", ">= 15000.5")),
            new Shape("string", "merchant", List.of("\"Shop A\"", "not(\"Shop A\")", "\"Shop A\",\"Shop B\"", "not(\"Shop A\",\"Shop B\")")),
            new Shape("boolean", "hour < 6", List.of("true", "false")),
            new Shape("boolean", "hour >= 9 and hour <= 18", List.of("true", "false")),
            new Shape("boolean", "amount * 2 > listPrice or quantity = 3", List.of("true", "false")),
            new Shape("number", "discountPct - yieldPct * (1 - discountPct / 100)", List.of("< 10", ">= 10", "> 18.5")),
            new Shape("number", "yieldPct / discountPct", List.of("> 0.3", "<= 0.3", "0.375")),
            new Shape("number", "-amount + listPrice", List.of("< 0", ">= 0")),
            new Shape("string", "weekday", List.of("\"Sat\",\"Sun\"", "not(\"Sat\",\"Sun\")")),
            new Shape("number", "quantity", List.of("> 2", "1")));

    @Test
    void thePwasDefaultTableRunsCompiled() {
        assertTrue(CustomRules.compile(CustomRulesTest.DEFAULT, "d").compiled());
    }

    @Test
    void compiledAndEngineAgreeOnRandomTablesAndOrders() {
        Random rnd = new Random(1205);
        int checked = 0, compiled = 0, fast = 0;
        for (int t = 0; t < 120; t++) {
            List<Shape> picked = new ArrayList<>(SHAPES);
            java.util.Collections.shuffle(picked, rnd);
            picked = picked.subList(0, 1 + rnd.nextInt(5));
            List<Field> fields = new ArrayList<>();
            for (int j = 0; j < picked.size(); j++) fields.add(new Field("f" + j, null, picked.get(j).type(), picked.get(j).expr()));
            List<Rule> rules = new ArrayList<>();
            for (int r = 0; r < 1 + rnd.nextInt(6); r++) {
                Map<String, String> tests = new HashMap<>();
                for (int j = 0; j < picked.size(); j++) {
                    if (rnd.nextInt(3) > 0) tests.put("f" + j, picked.get(j).tests().get(rnd.nextInt(picked.get(j).tests().size())));
                }
                rules.add(new Rule(tests, Action.values()[rnd.nextInt(3)], rnd.nextBoolean() ? null : "m" + r));
            }
            CustomRules cr = CustomRules.compile(new Table(fields, rules, Action.values()[rnd.nextInt(3)]), "t" + t);
            if (cr.compiled()) compiled++;
            for (int o = 0; o < 150; o++) {
                Map<String, Object> order = order(rnd);
                assertEquals(cr.evaluateOnEngine(order), cr.evaluate(order), "table " + t + " on " + order);
                if (cr.compiled() && cr.evaluateCompiled(order) != null) fast++;
                checked++;
            }
        }
        assertEquals(120, compiled, "every generated table should compile");
        assertTrue(checked >= 18_000);
        // Only missing attributes and zero divisors (FEEL null) go to the engine; most orders must be decided compiled.
        assertTrue(fast > checked * 0.8, "compiled decisions: " + fast + " of " + checked);
    }

    static Map<String, Object> order(Random rnd) {
        Map<String, Object> o = new HashMap<>();
        put(o, rnd, "amount", List.of(9000, 9000.0, 8999.99, 15000.5, 4500, 0, -3.5, 9001, rnd.nextInt(20000)));
        put(o, rnd, "listPrice", List.of(9000, 18000, 18000.0, 10000, 0));
        put(o, rnd, "discountPct", List.of(20, 20.0, 0, 12.5, 10));
        put(o, rnd, "yieldPct", List.of(7.5, 0, 10, 2.5, 4));
        put(o, rnd, "hour", List.of(0, 5, 6, 9, 18, 19, 23));
        put(o, rnd, "quantity", List.of(1, 2, 3, 3.0));
        put(o, rnd, "merchant", List.of("Shop A", "Shop B", "Shop C", ""));
        put(o, rnd, "weekday", List.of("Sat", "Sun", "Mon"));
        return o;
    }

    static void put(Map<String, Object> o, Random rnd, String k, List<Object> values) {
        if (rnd.nextInt(25) == 0) return;   // missing (null)
        o.put(k, values.get(rnd.nextInt(values.size())));
    }
}
