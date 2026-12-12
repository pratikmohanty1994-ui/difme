package dev.difme.spec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.difme.spec.expr.Expr;
import dev.difme.spec.front.Jcs;
import dev.difme.spec.pack.Template;
import dev.difme.spec.smt.Direct;
import dev.difme.spec.smt.Normal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The translators' output and the template checks, without solvers. */
class TranslatorTest {
    static final ObjectMapper JSON = new ObjectMapper();

    static Expr.Formula f(String json, Map<String, Long> params) throws Exception {
        return Expr.formula(JSON.readTree(json), Set.of("x", "y"), params);
    }

    @Test
    void the_two_translators_write_the_same_meaning_in_different_shapes() throws Exception {
        Expr.Formula g = f("{\"implies\":[{\"lt\":[{\"var\":\"x\"},{\"param\":\"p\"}]},{\"ne\":[{\"mul\":[{\"const\":-2},{\"var\":\"y\"}]},{\"sub\":[{\"var\":\"x\"},{\"const\":3}]}]}]}",
                Map.of("p", 5L));
        assertEquals("(=> (< x 5) (not (= (* (- 2) y) (- x 3))))", new Direct().translate(g));
        // x < 5 ⇒ −2y ≠ x − 3   becomes   ¬(x ≤ 4) ∨ (−x − 2y ≤ −4) ∨ (x + 2y ≤ 2)
        assertEquals("(or (<= (* (- 1) x) (- 5)) (or (<= (+ (* (- 1) x) (* (- 2) y)) (- 4)) (<= (+ x (* 2 y)) 2)))", new Normal().translate(g));
        // comparisons whose variables cancel are decided by the normaliser
        assertEquals("true", new Normal().translate(f("{\"le\":[{\"sub\":[{\"var\":\"x\"},{\"var\":\"x\"}]},{\"const\":0}]}", Map.of())));
        // x ≤ −2⁶³ moves 2⁶³ across, which no 64-bit integer holds: refused, never wrapped
        Expr.Formula edge = f("{\"le\":[{\"var\":\"x\"},{\"const\":-9223372036854775808}]}", Map.of());
        assertEquals("(<= x (- 9223372036854775808))", new Direct().translate(edge));
        assertThrows(Expr.Invalid.class, () -> new Normal().translate(edge));
    }

    @Test
    void templates_outside_the_language_are_refused() {
        assertThrows(Expr.Invalid.class, () -> f("{\"le\":[{\"mul\":[{\"var\":\"x\"},{\"var\":\"y\"}]},{\"const\":1}]}", Map.of()));
        assertThrows(Expr.Invalid.class, () -> f("{\"le\":[{\"var\":\"z\"},{\"const\":1}]}", Map.of()));
        assertThrows(Expr.Invalid.class, () -> f("{\"le\":[{\"param\":\"q\"},{\"const\":1}]}", Map.of()));
        assertThrows(Expr.Invalid.class, () -> f("{\"and\":[{\"le\":[{\"var\":\"x\"},{\"const\":1}]}]}", Map.of()));
        assertThrows(Expr.Invalid.class, () -> f("{\"le\":[{\"var\":\"x\"},{\"const\":1.5}]}", Map.of()));
        assertThrows(Expr.Invalid.class, () -> f("{\"le\":[{\"var\":\"x\"}],\"ge\":[]}", Map.of()));
        assertThrows(Expr.Invalid.class, () -> f("{\"le\":[{\"mul\":[{\"const\":9223372036854775807},{\"const\":2}]},{\"var\":\"x\"}]}", Map.of()));
        String deep = "{\"var\":\"x\"}";
        for (int i = 0; i < 40; i++) deep = "{\"neg\":" + deep + "}";
        String tooDeep = "{\"le\":[" + deep + ",{\"const\":0}]}";
        assertThrows(Expr.Invalid.class, () -> f(tooDeep, Map.of()));
    }

    @Test
    void a_template_is_checked_at_load_and_its_values_at_bind() throws Exception {
        JsonNode ok = JSON.readTree("""
                {"id":"t","version":"1","title":"t","tier":1,"kernel":"smt-model",
                 "params":{"cap":{"min":0,"max":10,"description":"c"}},
                 "deliverables":{"fee":{"min":0,"max":100,"description":"f"}},
                 "budget_param":"cap","fee":"fee","constraints":[{"le":[{"var":"fee"},{"param":"cap"}]}],"degenerate":[]}""");
        Template t = Template.parse("p", ok);
        assertEquals(3, t.bind(Map.of("cap", 4L)).constraints().size()); // two bounds and the constraint
        assertThrows(Expr.Invalid.class, () -> t.bind(Map.of("cap", 11L)));
        assertThrows(Expr.Invalid.class, () -> t.bind(Map.of()));
        assertThrows(Expr.Invalid.class, () -> t.bind(Map.of("cap", 1L, "other", 1L)));
        for (String bad : List.of("\"kernel\":\"smt-model\"", "\"budget_param\":\"cap\"", "\"fee\":\"fee\"")) {
            String broken = ok.toString().replace(bad, bad.replace("smt-model", "sat-drat").replace("\"cap\"", "\"fee\"").replace("\"fee\":\"fee\"", "\"fee\":\"cap\""));
            assertThrows(Expr.Invalid.class, () -> Template.parse("p", JSON.readTree(broken)), broken);
        }
        assertThrows(Expr.Invalid.class, () -> Template.parse("p", JSON.readTree(ok.toString().replace("\"fee\":{", "\"and\":{"))));
    }

    @Test
    void jcs_sorts_members_and_refuses_what_it_cannot_write_exactly() {
        assertEquals("{\"a\":[1,true,null],\"b\":\"\\u0001é\\n\"}", Jcs.canonicalize(new java.util.TreeMap<>(Map.of("b", "\u0001é\n", "a", java.util.Arrays.asList(1, true, null)))));
        assertThrows(IllegalArgumentException.class, () -> Jcs.canonicalize(Map.of("n", 1L << 53)));
        assertThrows(IllegalArgumentException.class, () -> Jcs.canonicalize(Map.of("d", 1.5)));
        assertThrows(IllegalArgumentException.class, () -> Jcs.canonicalize(Map.of("s", "\ud800")));
        assertTrue(Jcs.canonicalize(Map.of("s", "😀")).contains("😀"));
    }
}
