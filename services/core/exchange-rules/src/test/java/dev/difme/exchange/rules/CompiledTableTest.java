package dev.difme.exchange.rules;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The compiled decision tables must decide exactly like Fluxnova's DMN engine: every pack's tables are evaluated both
 * ways on random inputs (boundary values, wrong types and nulls included) and the matched rows must be equal, in order.
 */
class CompiledTableTest {
    static final Pattern INPUT = Pattern.compile("<inputExpression[^>]*typeRef=\"(\\w+)\"[^>]*>\\s*<text>(\\w+)</text>");
    static final Pattern CELL_VAR = Pattern.compile("(?:&lt;|&gt;|<|>)=?\\s*([A-Za-z_]\\w*)");
    static final Pattern DECISION = Pattern.compile("<decision\\s[^>]*id=\"([^\"]+)\"(.*?)</decision>", Pattern.DOTALL);

    static boolean hasTables(Path pack) {
        if (!Files.isDirectory(pack.resolve("rules"))) return false;
        try (var dmn = Files.newDirectoryStream(pack.resolve("rules"), "*.dmn")) {
            return dmn.iterator().hasNext();
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @Test
    void everyPackTableIsCompiledAndAgreesWithTheEngine() throws Exception {
        Random rnd = new Random(20261205);
        int checked = 0, fast = 0;
        try (Stream<Path> packs = Files.list(Path.of("../../../verticals"))) {
            // auction packs carry DMN tables; mandate packs (kind: mandate, e.g. mf-invest) carry Rego, checked by opa test
            for (Path pack : packs.filter(CompiledTableTest::hasTables).sorted().toList()) {
                PackRules rules = PackRules.load(pack);
                assertEquals(rules.decisionIds(), rules.compiledIds(), pack + ": every table should compile");
                StringBuilder xml = new StringBuilder();
                try (var files = Files.newDirectoryStream(pack.resolve("rules"), "*.dmn")) {
                    for (Path f : files) xml.append(Files.readString(f));
                }
                Matcher d = DECISION.matcher(xml);
                while (d.find()) {
                    String id = d.group(1);
                    Map<String, String> vars = new LinkedHashMap<>();
                    Matcher in = INPUT.matcher(d.group(2));
                    while (in.find()) vars.put(in.group(2), in.group(1));
                    Matcher cv = CELL_VAR.matcher(d.group(2));
                    while (cv.find()) if (!cv.group(1).equals("null")) vars.putIfAbsent(cv.group(1), "number");
                    for (int i = 0; i < 5_000; i++) {
                        Map<String, Object> input = new HashMap<>();
                        vars.forEach((k, type) -> input.put(k, value(type, rnd)));
                        List<Finding> engine = rules.evaluateOnEngine(id, input);
                        List<Finding> both = rules.evaluate(id, input);
                        assertEquals(engine, both, id + " on " + input);
                        if (rules.compiledOrNull(id, input) != null) fast++;
                        checked++;
                    }
                }
            }
        }
        assertTrue(checked >= 15_000, "checked " + checked);
        assertTrue(fast > checked * 0.6, "compiled decisions: " + fast + " of " + checked);
    }

    static Object value(String type, Random rnd) {
        int r = rnd.nextInt(40);
        if (r == 0) return null;
        return switch (type) {
            case "string" -> List.of("A", "B", "IN_DOMESTIC_AFA", "US_GLOBAL", "", "a").get(rnd.nextInt(6));
            case "boolean" -> rnd.nextBoolean();
            default -> {
                List<Object> picks = new ArrayList<>(List.of(0, 1, 5, 30, 850, 849.99, 850.0, 1000, 16000.0, 15000.0, -1.5));
                picks.add(rnd.nextInt(2000));
                picks.add(rnd.nextDouble() * 20000);
                yield picks.get(rnd.nextInt(picks.size()));
            }
        };
    }

    @Test
    void outsideTheSubsetTheEngineDecides() {
        String dmn = """
                <decisionTable hitPolicy="COLLECT">
                  <input id="i"><inputExpression typeRef="number"><text>a + b</text></inputExpression></input>
                  <output name="code"/><output name="severity"/><output name="message"/>
                  <rule><inputEntry><text>&gt; 1</text></inputEntry>
                    <outputEntry><text>"X"</text></outputEntry><outputEntry><text>"BLOCK"</text></outputEntry><outputEntry><text>"m"</text></outputEntry></rule>
                </decisionTable>""";
        assertNull(CompiledTable.compile(dmn), "an expression input is left to the engine");
        String between = dmn.replace("a + b", "a").replace("&gt; 1", "[1..5]");
        assertNull(CompiledTable.compile(between), "a range is left to the engine");
        CompiledTable simple = CompiledTable.compile(dmn.replace("a + b", "a"));
        assertNotNull(simple);
        assertEquals(1, simple.evaluate(Map.of("a", 2)).size());
        assertEquals(0, simple.evaluate(Map.of("a", 1)).size());
        Map<String, Object> missing = new HashMap<>();
        missing.put("a", null);
        assertNull(simple.evaluate(missing), "null goes to the engine (FEEL's null semantics)");
        assertNull(simple.evaluate(Map.of("a", "2")), "a wrong type goes to the engine");
    }
}
