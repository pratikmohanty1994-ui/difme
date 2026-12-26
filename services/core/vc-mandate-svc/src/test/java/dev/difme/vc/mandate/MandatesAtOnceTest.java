package dev.difme.vc.mandate;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.schema.Schemas;
import dev.difme.vc.store.Db;
import dev.difme.vc.store.VcSchema;
import dev.difme.vc.surface.SurfaceEvents;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Many purchases under one mandate at the same moment, on YugabyteDB as it is deployed (serializable by default). H2 has
 * neither its conflicts nor its deadlocks: cluster run 34 answered 66 of 901 checks with an error (2026-12-26).
 * VC_TEST_DB=jdbc:postgresql://127.0.0.1:15433/yugabyte?user=yugabyte
 */
@EnabledIfEnvironmentVariable(named = "VC_TEST_DB", matches = "jdbc:postgresql:.+")
class MandatesAtOnceTest extends MandateFixture {
    static final int CALLERS = 16, EACH = 25;

    @BeforeEach
    void yugabyte() throws Exception {
        db.close();
        db = new Db(System.getenv("VC_TEST_DB"), "yugabyte", "", 8, VcSchema.DDL);
        db.tx(c -> {
            try (var s = c.createStatement()) {
                return s.executeUpdate("DELETE FROM vc_mandate");       // the status numbers start at 1 in every test
            }
        });
        mandates = new Mandates(db, new Schemas(), new SurfaceEvents((device, eat, nonce, bin) -> new dev.difme.vc.surface.EatAppraiser.Appraisal(true, List.of()), 300),
                now::get, new Mandates.Config("did:web:vc.difme.local", "https://vc.difme.local", 1, 1024, 60));
    }

    @Test
    void everyPurchaseGetsAnAnswerAndIsCountedOnce() throws Exception {
        ObjectNode m = mandate(1_000_000);
        Map<String, Integer> answers = atOnce(CALLERS, EACH, (w, i) -> answer(m, "nonce-of-worker-" + w + "-" + i));
        assertEquals(Map.of("allowed", CALLERS * EACH), answers);
        assertEquals(CALLERS * EACH * 100L, mandates.get(m.path("mandate_id").asText()).spent_minor());
    }

    @Test
    void theCapHoldsWhenManyAskForTheLastOfIt() throws Exception {
        ObjectNode m = mandate(5_000);
        Map<String, Integer> answers = atOnce(CALLERS, 10, (w, i) -> answer(m, "nonce-of-worker-" + w + "-" + i));
        assertEquals(Map.of("allowed", 50, "[over_cumulative_cap]", CALLERS * 10 - 50), answers);
        assertEquals(5_000, mandates.get(m.path("mandate_id").asText()).spent_minor());
    }

    @Test
    void purchasesAndTheirReleasesAtOnce() throws Exception {
        ObjectNode m = mandate(1_000_000);
        String id = m.path("mandate_id").asText();
        Map<String, Integer> answers = atOnce(CALLERS, 10, (w, i) -> {
            ObjectNode c = closed(m, 100, "nonce-of-worker-" + w + "-" + i);
            if (!mandates.check(id, sign(c, agent), List.of()).allowed()) return "refused";
            return "released " + mandates.release(id, c.path("mandate_id").asText(), "payment_failed").releasedMinor();
        });
        assertEquals(Map.of("released 100", CALLERS * 10), answers);
        assertEquals(0, mandates.get(id).spent_minor());
    }

    /** With a monthly limit too, so all three tables are written. */
    private ObjectNode mandate(long cap) {
        ObjectNode m = open(Mandates.uuid7(), 1_000, cap, false);
        ((ObjectNode) m.path("policy_constraints")).put("monthly_cap_minor", cap);
        register(m);
        return m;
    }

    private String answer(ObjectNode m, String nonce) {
        Mandates.Check c = mandates.check(m.path("mandate_id").asText(), sign(closed(m, 100, nonce), agent), List.of());
        return c.allowed() ? "allowed" : c.reasons().toString();
    }

    interface Call { String run(int worker, int i) throws Exception; }

    private static Map<String, Integer> atOnce(int callers, int each, Call call) throws Exception {
        Map<String, Integer> answers = new TreeMap<>();
        long t0 = System.nanoTime();
        try (var pool = Executors.newFixedThreadPool(callers)) {
            List<Callable<List<String>>> work = new ArrayList<>();
            for (int w = 0; w < callers; w++) {
                int worker = w;
                work.add(() -> {
                    List<String> got = new ArrayList<>();
                    for (int i = 0; i < each; i++) {
                        try {
                            got.add(call.run(worker, i));
                        } catch (RuntimeException e) {
                            got.add(String.valueOf(e.getMessage()).split("\\(|\n")[0].strip());
                        }
                    }
                    return got;
                });
            }
            for (Future<List<String>> f : pool.invokeAll(work)) for (String a : f.get()) answers.merge(a, 1, Integer::sum);
        }
        System.out.printf("at once: %s in %d ms%n", answers, (System.nanoTime() - t0) / 1_000_000);
        return answers;
    }
}
