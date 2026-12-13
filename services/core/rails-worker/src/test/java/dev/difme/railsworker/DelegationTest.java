package dev.difme.railsworker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** ADR-038 B7: the bank app's delegation, with the customer's device as the only signer and the fee held on their own account. */
class DelegationTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String X = "http://exchange", M = "http://mandates", S = "http://spec";
    static final String TASK = "01938f2a-7c00-7abc-8def-0123456789ab", MANDATE = "01938f2a-7c00-7abc-9def-0123456789ab";
    static final String KEY = "01938f2a-7c00-7abc-adef-0123456789ab", KID = "a".repeat(43);
    static final Fineract.Account ESCROW = new Fineract.Account(500, 50, 1, "DIFME task escrow", 0);

    /** The task holds datatable and the money movements, in memory. */
    static final class FakeLedger implements Delegation.Ledger {
        final Map<Long, ObjectNode> rows = new HashMap<>();
        final List<String> log = new ArrayList<>();
        long next = 1;
        boolean insufficient;

        public long holdAmount(long accountId, long amountMinor, String reason) {
            if (insufficient) throw new Fineract.Insufficient("no");
            log.add("hold " + accountId + " " + amountMinor);
            return 900 + next;
        }
        public void releaseAmount(long accountId, long holdTxnId) { log.add("release " + accountId + " " + holdTxnId); }
        public JsonNode taskHolds(long clientId) {
            ArrayNode a = JSON.createArrayNode();
            rows.values().stream().filter(r -> r.path("client_id").asLong() == clientId).forEach(r -> a.add(r.deepCopy()));
            return a;
        }
        public JsonNode taskHoldsIn(String state) {
            ArrayNode a = JSON.createArrayNode();
            rows.values().stream().filter(r -> state.equals(r.path("state").asText())).forEach(r -> a.add(r.deepCopy()));
            return a;
        }
        public long addTaskHold(long clientId, String taskId, long accountId, long holdTxn, long amountMinor) {
            long id = next++;
            rows.put(id, JSON.createObjectNode().put("id", id).put("client_id", clientId).put("task_id", taskId).put("account_id", Long.toString(accountId))
                    .put("hold_txn", Long.toString(holdTxn)).put("amount_minor", Long.toString(amountMinor)).put("state", "OPEN"));
            return id;
        }
        public void setTaskHoldState(long clientId, long rowId, String state) { rows.get(rowId).put("state", state); }
        public JsonNode client(long clientId) { return JSON.createObjectNode().put("officeId", 1); }
        public long transfer(String key, Fineract.Account from, Fineract.Account to, long amountMinor, String note) {
            log.add("transfer " + key + " " + from.id() + "->" + to.id() + " " + amountMinor);
            return 1;
        }
    }

    /** The platform: fixed replies by "METHOD url", every call recorded. */
    static final class FakePlatform implements Delegation.Platform {
        final Map<String, Delegation.Reply> replies = new HashMap<>();
        final List<String> calls = new ArrayList<>();

        void on(String call, int status, String body) { replies.put(call, new Delegation.Reply(status, body)); }

        public Delegation.Reply call(String method, String url, String body, String key) {
            calls.add(method + " " + url + (body == null ? "" : " " + body));
            return replies.getOrDefault(method + " " + url, new Delegation.Reply(404, "{\"title\":\"not found\"}"));
        }
    }

    FakeLedger ledger;
    FakePlatform platform;
    Delegation d;

    @BeforeEach
    void setUp() {
        CustomerBank bank = new CustomerBank(new CustomerBankTest.FakeCbs(), 1_000_00, Clock.fixed(Instant.parse("2026-12-13T00:00:00Z"), ZoneOffset.UTC));
        ledger = new FakeLedger();
        platform = new FakePlatform();
        d = new Delegation(bank, ledger, platform, new Delegation.Config(S, X, M), () -> ESCROW);
        platform.on("GET " + X + "/v1/tasks/" + TASK + "/principal", 200, "{\"principal\":\"" + Delegation.principal("cust-a") + "\"}");
    }

    static String b64(String s) { return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8)); }

    static String jws(String header) { return b64(header) + "." + b64("{\"open_mandate_id\":\"" + MANDATE + "\"}") + ".c2ln"; }

    static int status(Runnable r) { return assertThrows(Delegation.Failed.class, r::run).status; }

    void task(String state, long paid, long slashed) {
        platform.on("GET " + X + "/v1/tasks/" + TASK, 200, "{\"task_id\":\"" + TASK + "\",\"state\":\"" + state + "\",\"paid_minor\":" + paid + ",\"slashed_minor\":" + slashed + "}");
    }

    @Test
    void theDeviceSignsAndTheMandateIsTheCustomersOwn() {
        assertEquals(422, status(() -> d.open("cust-a", KEY, jws("{\"alg\":\"ES256\"}"))));            // no kid: not the device
        platform.on("GET " + M + "/v1/mandates/" + MANDATE, 200, "{\"holder_jkt\":\"" + "b".repeat(43) + "\"}");
        assertEquals(403, status(() -> d.open("cust-a", KEY, jws("{\"alg\":\"ES256\",\"kid\":\"" + KID + "\"}"))));
        assertFalse(platform.calls.stream().anyMatch(c -> c.startsWith("POST " + X + "/v1/tasks ")), "nothing reached the exchange");

        platform.on("GET " + M + "/v1/mandates/" + MANDATE, 200, "{\"holder_jkt\":\"" + KID + "\"}");
        platform.on("POST " + X + "/v1/tasks", 201, "{\"task_id\":\"" + TASK + "\",\"state\":\"OPEN\"}");
        assertEquals("OPEN", d.open("cust-a", KEY, jws("{\"alg\":\"ES256\",\"kid\":\"" + KID + "\"}")).path("state").asText());
    }

    @Test
    void anotherCustomersTaskIsNotFound() {
        task("FUNDED", 0, 0);
        assertEquals(404, status(() -> d.task("cust-b", TASK)));
        assertEquals(404, status(() -> d.award("cust-b", KEY, TASK)));
        assertEquals(404, status(() -> d.task("cust-a", "../tasks")));
        assertThrows(CustomerBank.NotFound.class, () -> d.task("nobody", TASK));
        // and cust-a cannot fund from cust-b's account
        assertEquals(404, status(() -> d.fund("cust-a", KEY, TASK, 22, 300, "sha256:x", "p")));
        assertTrue(ledger.log.isEmpty());
    }

    @Test
    void theFeeIsHeldBeforeFundingAndReleasedOnARefusal() {
        platform.on("POST " + X + "/v1/tasks/" + TASK + "/fund", 200, "{\"state\":\"FUNDED\"}");
        d.fund("cust-a", KEY, TASK, 11, 300, "sha256:x", "p");
        assertEquals(List.of("hold 11 300"), ledger.log);
        assertEquals("OPEN", ledger.rows.get(1L).path("state").asText());
        d.fund("cust-a", KEY, TASK, 11, 300, "sha256:x", "p");                                          // a retry holds nothing more
        assertEquals(1, ledger.log.size());

        ledger.rows.clear();
        ledger.log.clear();
        platform.on("POST " + X + "/v1/tasks/" + TASK + "/fund", 409, "{\"title\":\"the spec changed\"}");
        assertEquals(409, status(() -> d.fund("cust-a", KEY, TASK, 11, 300, "sha256:y", "p")));
        assertEquals("release 11 902", ledger.log.get(1));
        assertEquals("RELEASED", ledger.rows.get(2L).path("state").asText());

        ledger.insufficient = true;
        assertEquals(422, status(() -> d.fund("cust-a", KEY, TASK, 11, 300, "sha256:x", "p")));
    }

    @Test
    void anUnreachableExchangeLeavesTheHoldForTheSweep() {
        platform.on("POST " + X + "/v1/tasks/" + TASK + "/fund", 503, "");
        assertEquals(503, status(() -> d.fund("cust-a", KEY, TASK, 11, 300, "sha256:x", "p")));
        assertEquals("OPEN", ledger.rows.get(1L).path("state").asText());
        platform.on("GET " + X + "/v1/tasks/" + TASK, 404, "");                                         // never opened there
        assertEquals(0, d.sweep());
        task("EXPIRED", 0, 0);
        assertEquals(1, d.sweep());
        assertEquals(List.of("hold 11 300", "release 11 901"), ledger.log);
        assertEquals("SETTLED", ledger.rows.get(1L).path("state").asText());
    }

    @Test
    void aCompletedTaskPaysTheFeeIntoEscrow() {
        ledger.addTaskHold(1, TASK, 11, 77, 300);
        task("SUBMITTED", 0, 0);
        assertEquals(0, d.sweep());
        task("COMPLETED", 250, 0);
        platform.on("GET " + X + "/v1/tasks/" + TASK + "/validations", 200, "[]");
        assertEquals("COMPLETED", d.task("cust-a", TASK).path("task").path("state").asText());
        assertEquals(List.of("release 11 77", "transfer task-" + TASK + "-fee 11->500 250"), ledger.log);
        assertEquals("SETTLED", ledger.rows.get(1L).path("state").asText());
        assertEquals(0, d.sweep());                                                                       // settled once
    }

    @Test
    void aRejectedTaskCreditsTheSlashedBond() {
        ledger.addTaskHold(1, TASK, 11, 77, 300);
        ledger.rows.get(1L).put("state", "PAYING");                                                       // released before a crash
        task("REJECTED", 0, 40);
        assertEquals(1, d.sweep());
        assertEquals(List.of("transfer task-" + TASK + "-bond 500->11 40"), ledger.log);
    }

    @Test
    void theCustomerNeverNamesTheBuyerNorSendsAPrivateKey() {
        ObjectNode intent = JSON.createObjectNode().put("objective", "x").put("buyer", "spiffe://evil/ns/a/sa/b");
        assertEquals(400, status(() -> d.intent("cust-a", intent)));
        ObjectNode jwk = JSON.createObjectNode().put("kty", "EC").put("d", "secret");
        assertEquals(400, status(() -> d.registerKey("cust-a", KEY, jwk)));
        assertTrue(platform.calls.isEmpty());
    }
}
