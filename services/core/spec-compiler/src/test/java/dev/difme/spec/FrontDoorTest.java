package dev.difme.spec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.difme.spec.api.Wiring;
import dev.difme.spec.audit.Audit;
import dev.difme.spec.front.FrontDoor;
import dev.difme.spec.front.Jcs;
import dev.difme.spec.front.Ports;
import dev.difme.spec.smt.Direct;
import dev.difme.spec.smt.Normal;
import dev.difme.spec.smt.Solvers;
import dev.difme.spec.store.Db;
import dev.difme.spec.store.Intents;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The front door's routes and rounds, with the real audit and an in-memory database. */
class FrontDoorTest {
    static final long NOW = 1_800_000_000L;
    static final String BUYER = "spiffe://difme.local/ns/partner-agent/sa/partner-agent";
    static final String KERNEL = "sha256:" + "ab".repeat(32);
    static final String ACCOUNT_OPEN = "https://schemas.difme.local/difme.action.account-open.v1.json";
    static final String PURCHASE = "https://schemas.difme.local/difme.action.purchase.v1.json";
    static final ObjectMapper JSON = new ObjectMapper();

    final Map<String, Ports.Mandate> mandates = new HashMap<>();
    int providers = 2;
    boolean down;
    FrontDoor door;

    static String uuid7(int n) {
        return String.format("0193%04x-0000-7000-8000-%012x", n, n);
    }

    /** The audit's solvers are real where a test reaches the audit, and absent (never run) where it does not. */
    FrontDoor door(String kernel, boolean audits) throws Exception {
        Solvers solvers = audits ? Tools.solvers()
                : new Solvers(new Solvers.Paths(Path.of("/nonexistent"), Path.of("/nonexistent"), Path.of("/nonexistent"), Path.of("/nonexistent")), Duration.ofSeconds(1));
        Db db = new Db("jdbc:h2:mem:fd" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "", 2);
        Ports.Mandates m = id -> {
            if (down) throw new Ports.Unavailable("vc-mandate-svc: connection refused");
            return Optional.ofNullable(mandates.get(id));
        };
        return new FrontDoor(AuditTest.PACKS, m, tier -> providers, new Audit(solvers, new Direct(), new Normal()), new Intents(db),
                Wiring.taskSpecSchema(), new FrontDoor.Config(name -> kernel, 2_592_000), () -> NOW);
    }

    @BeforeEach
    void setUp() throws Exception {
        door = door(KERNEL, false);
        mandates.put(uuid7(1), new Ports.Mandate(uuid7(1), "signed", 0, 50_000, "INR", 10_000, FrontDoor.TASK_ACTION, true, NOW + 86_400 * 60));
        mandates.put(uuid7(2), new Ports.Mandate(uuid7(2), "registered", 0, 500_000, "INR", 100_000, ACCOUNT_OPEN, false, NOW + 86_400));
        mandates.put(uuid7(4), new Ports.Mandate(uuid7(4), "registered", 20_000, 200_000, "INR", 50_000, PURCHASE, false, NOW + 86_400));
        mandates.put(uuid7(3), new Ports.Mandate(uuid7(3), "revoked", 0, 50_000, "INR", 10_000, FrontDoor.TASK_ACTION, false, NOW + 86_400));
    }

    static FrontDoor.Intent allocation(int intent, int mandate, long maxEquity, long minDebt, long minEach, long maxFee) {
        return new FrontDoor.Intent(uuid7(intent), uuid7(mandate), "Split ₹10,000 across equity, debt and gold", "fr05-grow", "allocation-3",
                Map.of("amount_minor", 1_000_000L, "max_equity_pct", maxEquity, "min_debt_pct", minDebt, "min_each_minor", minEach, "max_fee_minor", maxFee),
                500, NOW + 3_600);
    }

    static String hash(FrontDoor.Intent in) {
        return Integer.toHexString(in.hashCode());
    }

    Map<String, Object> submit(FrontDoor.Intent in) {
        return door.submit(in, BUYER, hash(in));
    }

    @Test
    void every_dead_end_is_route_none_with_what_is_missing_and_is_recorded() {
        Map<String, Object> noMandate = submit(allocation(10, 9, 60, 20, 100_000, 5_000));
        assertEquals("none", noMandate.get("route"));
        assertTrue(noMandate.get("missing").toString().contains(uuid7(9)));
        assertEquals("the open mandate is revoked", submit(allocation(11, 3, 60, 20, 100_000, 5_000)).get("reason"));
        FrontDoor.Intent unknown = new FrontDoor.Intent(uuid7(12), uuid7(1), "x", "fr99-none", null, Map.of(), 0, NOW + 60);
        Map<String, Object> u = submit(unknown);
        assertEquals("none", u.get("route"));
        assertTrue(u.get("missing").toString().contains("fr05-grow/allocation-3"), u.toString());
        FrontDoor.Intent noTemplate = new FrontDoor.Intent(uuid7(13), uuid7(1), "x", "fr05-grow", "nope", Map.of(), 0, NOW + 60);
        assertTrue(submit(noTemplate).get("missing").toString().contains("allocation-3"));
        // a market template under an account-opening mandate
        assertTrue(((String) submit(allocation(14, 2, 60, 20, 100_000, 5_000)).get("reason")).contains("does not allow funding tasks"));
        providers = 0;
        assertEquals("no provider on the exchange serves Tier 1 yet", submit(allocation(15, 1, 60, 20, 100_000, 5_000)).get("reason"));
        for (int i = 10; i <= 15; i++) assertEquals(1, door.history(uuid7(i)).size());
    }

    @Test
    void no_pinned_kernel_means_no_draft() throws Exception {
        door = door(null, false);
        assertEquals("the exchange's verifier has no smt-model kernel", submit(allocation(20, 1, 60, 20, 100_000, 5_000)).get("reason"));
    }

    @Test
    void an_in_house_pack_routes_to_closed_mandates() {
        FrontDoor.Intent in = new FrontDoor.Intent(uuid7(30), uuid7(2), "Open a savings account for me", "account-open", null, Map.of(), 0, NOW + 60);
        Map<String, Object> r = submit(in);
        assertEquals("in_house", r.get("route"));
        @SuppressWarnings("unchecked") Map<String, Object> h = (Map<String, Object>) r.get("in_house");
        assertEquals("/v1/mandates/" + uuid7(2) + "/closed", h.get("closed_mandates"));
        assertEquals(100_000L, ((Number) h.get("headroom_minor")).longValue());
        // the same pack under a task-funding mandate is not in-house work
        FrontDoor.Intent other = new FrontDoor.Intent(uuid7(31), uuid7(1), "Open a savings account for me", "account-open", null, Map.of(), 0, NOW + 60);
        assertEquals("none", submit(other).get("route"));
    }

    @Test
    void a_purchase_on_the_exchange_is_the_shopping_agents_work_under_a_purchase_mandate() {
        // fr01-buy is an exchange vertical, not a mandate pack: it names the purchase action schema, so DIFME's
        // shopping agent buys under the shopper's open mandate (OfferMate); headroom is min(max order, cap − spent)
        Map<String, Object> r = submit(new FrontDoor.Intent(uuid7(40), uuid7(4), "Buy this phone for me", "fr01-buy", null, Map.of(), 0, NOW + 60));
        assertEquals("in_house", r.get("route"));
        @SuppressWarnings("unchecked") Map<String, Object> h = (Map<String, Object>) r.get("in_house");
        assertEquals(PURCHASE, h.get("action_schema"));
        assertEquals(50_000L, ((Number) h.get("headroom_minor")).longValue());
        // an account-opening mandate cannot buy things
        assertEquals("none", submit(new FrontDoor.Intent(uuid7(41), uuid7(2), "Buy this phone for me", "fr01-buy", null, Map.of(), 0, NOW + 60)).get("route"));
    }

    @Test
    void counterexamples_come_back_then_the_tightened_draft_counts_them_resolved() throws Exception {
        door = door(KERNEL, true);
        Map<String, Object> loose = submit(allocation(40, 1, 100, 0, 0, 5_000));
        assertEquals("market", loose.get("route"));
        assertEquals("needs_changes", loose.get("status"));
        @SuppressWarnings("unchecked") Map<String, Object> audit = (Map<String, Object>) loose.get("audit");
        assertEquals(2, ((List<?>) audit.get("counterexamples")).size());
        assertEquals(Audit.CAVEAT, audit.get("caveat"));

        FrontDoor.Intent tight = allocation(40, 1, 60, 20, 100_000, 5_000);
        Map<String, Object> draft = submit(tight);
        assertEquals("draft", draft.get("status"), draft.toString());
        assertEquals(2, draft.get("round"));
        @SuppressWarnings("unchecked") Map<String, Object> spec = (Map<String, Object>) draft.get("spec");
        assertEquals(List.of(), Wiring.taskSpecSchema().apply(spec));
        @SuppressWarnings("unchecked") Map<String, Object> au = (Map<String, Object>) spec.get("audit");
        assertEquals(2, au.get("translators_agreed"));
        assertEquals(2, au.get("counterexamples_resolved"));
        assertEquals(5_000L, ((Number) spec.get("max_fee_minor")).longValue());
        assertEquals(uuid7(40), spec.get("task_id"));
        assertEquals(BUYER, spec.get("buyer"));
        @SuppressWarnings("unchecked") Map<String, Object> v = (Map<String, Object>) spec.get("verification");
        assertEquals(KERNEL, v.get("kernel_digest"));
        assertTrue(((List<?>) v.get("formal_constraints")).contains("(declare-const fee_minor Int)"));
        // the bytes to sign are the JCS form of the spec, and the digest is their SHA-256
        byte[] jcs = Base64.getUrlDecoder().decode((String) draft.get("spec_jcs"));
        assertEquals(Jcs.canonicalize(JSON.readValue(jcs, Map.class)), new String(jcs, StandardCharsets.UTF_8));
        assertEquals(Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(jcs)), draft.get("spec_digest"));

        // the same submission again is the recorded answer, not a new round
        assertEquals(draft, submit(tight));
        assertEquals(2, door.history(uuid7(40)).size());
    }

    @Test
    void an_intent_is_bound_to_its_mandate_buyer_and_pack() {
        submit(allocation(50, 1, 60, 20, 100_000, 5_000));
        FrontDoor.Refused e = assertThrows(FrontDoor.Refused.class, () -> submit(allocation(50, 3, 60, 20, 100_000, 5_000)));
        assertEquals(409, e.status);
        FrontDoor.Intent in = allocation(50, 1, 60, 20, 100_000, 5_000);
        assertEquals(409, assertThrows(FrontDoor.Refused.class,
                () -> door.submit(in, "spiffe://difme.local/ns/other/sa/other", hash(in) + "x")).status);
    }

    @Test
    void bad_values_and_terms_are_refused_on_the_market_route() throws Exception {
        door = door(KERNEL, true);
        Map<String, Object> range = submit(allocation(60, 1, 160, 20, 100_000, 5_000));
        assertEquals("refused", range.get("status"));
        assertTrue(range.get("reason").toString().startsWith("params.max_equity_pct"), range.toString());
        FrontDoor.Intent late = new FrontDoor.Intent(uuid7(61), uuid7(1), "x", "fr05-grow", "allocation-3", Map.of(), 0, NOW + 86_400 * 90);
        assertTrue(submit(late).get("reason").toString().startsWith("expires_at"));
        // a budget over the mandate's headroom (max order 10 000) is an audit finding, with the over-charging answer shown
        Map<String, Object> over = submit(allocation(62, 1, 60, 20, 100_000, 20_000));
        assertEquals("needs_changes", over.get("status"));
        assertTrue(over.get("missing").toString().contains("budget:"));
    }

    @Test
    void an_unavailable_dependency_is_a_deferred_round_and_a_retry_decides() throws Exception {
        door = door(KERNEL, true);
        down = true;
        FrontDoor.Intent in = allocation(70, 1, 60, 20, 100_000, 5_000);
        assertThrows(Ports.Unavailable.class, () -> submit(in));
        assertEquals("deferred", door.history(uuid7(70)).get(0).get("status"));
        down = false;
        Map<String, Object> r = submit(in);
        assertEquals("draft", r.get("status"));
        assertEquals(2, r.get("round"));
    }
}
