package dev.difme.railsworker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import dev.difme.vc.jose.Signer;
import dev.difme.vc.schema.Schemas;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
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
    static final Fineract.Account ESCROW = new Fineract.Account(500, 50, 1, "bank-tasks-settlement", 0);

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
                    .put("hold_txn", Long.toString(holdTxn)).put("amount_minor", Long.toString(amountMinor)).put("state", "HELD"));
            return id;
        }
        public void setTaskHoldState(long clientId, long rowId, String state) { rows.get(rowId).put("state", state); }
        final Map<Long, ObjectNode> limits = new java.util.TreeMap<>();
        public JsonNode taskLimits(long clientId) {
            ArrayNode a = JSON.createArrayNode();
            limits.values().stream().filter(r -> r.path("client_id").asLong() == clientId).forEach(r -> a.add(r.deepCopy()));
            return a;
        }
        public void addTaskLimit(long clientId, String mandateId, String digest, String salt, long expiresAt) {
            long id = limits.size() + 1;
            limits.put(id, JSON.createObjectNode().put("id", id).put("client_id", clientId).put("mandate_id", mandateId).put("digest", digest)
                    .put("salt", salt).put("expires_at", Long.toString(expiresAt)).put("state", "DRAFT"));
        }
        public void setTaskLimitState(long clientId, long rowId, String state) { limits.get(rowId).put("state", state); }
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

    static final Clock NOW = Clock.fixed(Instant.parse("2026-12-13T00:00:00Z"), ZoneOffset.UTC);
    static final String CLOSED = "POST " + M + "/v1/mandates/" + MANDATE + "/closed", RELEASE = "POST " + M + "/v1/mandates/" + MANDATE + "/release";
    static final KeyPair AGENT = ec(), DEVICE = ec();

    static KeyPair ec() {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
            g.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
            return g.generateKeyPair();
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static Signer signer(KeyPair k) {
        return new Signer() {
            public String alg() { return "ES256"; }
            public String kid() { return "bank-agent"; }
            public byte[] sign(byte[] in) {
                try {
                    var s = java.security.Signature.getInstance("SHA256withECDSA");
                    s.initSign(k.getPrivate());
                    s.update(in);
                    return Jws.rs(s.sign());
                } catch (java.security.GeneralSecurityException e) {
                    throw new IllegalStateException(e);
                }
            }
        };
    }

    /** The bodies sent to one endpoint, in order. */
    List<JsonNode> sent(String call) {
        return platform.calls.stream().filter(c -> c.startsWith(call + " ")).map(c -> Delegation.json(c.substring(call.length() + 1))).toList();
    }

    @BeforeEach
    void setUp() {
        CustomerBank bank = new CustomerBank(new CustomerBankTest.FakeCbs(), 1_000_00, NOW);
        ledger = new FakeLedger();
        platform = new FakePlatform();
        d = new Delegation(bank, ledger, platform, new Delegation.Config(S, X, M), new TaskLimits(ledger, platform,
                new TaskLimits.Config(M, "spiffe://difme.local/ns/rails/sa/rails-worker", "did:web:vc.difme.local", "https://vc.difme.local/status/1", 1000),
                new TaskLimits.AgentKey(signer(AGENT), AGENT::getPublic), NOW), () -> ESCROW);
        ledger.addTaskLimit(1, MANDATE, "d".repeat(43), "s", NOW.instant().getEpochSecond() + 86_400);
        ledger.setTaskLimitState(1, 1, "ACTIVE");
        platform.on(CLOSED, 200, "{\"allowed\":true,\"reasons\":[]}");
        platform.on(RELEASE, 200, "{}");
        platform.on("GET " + X + "/v1/tasks/" + TASK + "/principal", 200, "{\"principal\":\"" + Delegation.principal("cust-a") + "\",\"open_mandate_id\":\"" + MANDATE + "\"}");
    }

    static String b64(String s) { return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8)); }

    static String jws(String header) { return b64(header) + "." + b64("{\"open_mandate_id\":\"" + MANDATE + "\"}") + ".c2ln"; }

    static int status(Runnable r) { return assertThrows(Delegation.Failed.class, r::run).status; }

    void task(String state, long paid, long slashed) { task(state, paid, slashed, slashed > 0 ? true : null); }

    void task(String state, long paid, long slashed, Boolean paidOut) {
        platform.on("GET " + X + "/v1/tasks/" + TASK, 200, "{\"task_id\":\"" + TASK + "\",\"state\":\"" + state + "\",\"paid_minor\":" + paid + ",\"slashed_minor\":" + slashed + ",\"slash_paid_out\":" + paidOut + "}");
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
        ledger.limits.clear();                                                                            // a mandate not set up at this bank
        assertEquals(403, status(() -> d.open("cust-a", KEY, jws("{\"alg\":\"ES256\",\"kid\":\"" + KID + "\"}"))));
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

        assertEquals(1, sent(RELEASE).size());
        assertEquals(TaskLimits.closedId(TASK, 2), sent(RELEASE).get(0).path("closed_mandate_id").asText());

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
    void aFundingIsReservedAgainstTheCustomersLimit() throws Exception {
        platform.on("POST " + X + "/v1/tasks/" + TASK + "/fund", 200, "{\"state\":\"FUNDED\"}");
        String digest = "x".repeat(43);
        d.fund("cust-a", KEY, TASK, 11, 300, digest, "p");
        d.fund("cust-a", KEY, TASK, 11, 300, digest, "p");
        assertEquals(1, sent(CLOSED).size(), "a retry reserves nothing more");
        Jws.Parsed j = Jws.verify(sent(CLOSED).get(0).path("jws").asText(), AGENT.getPublic());
        JsonNode m = j.payload();
        assertEquals(MANDATE, m.path("open_mandate_id").asText());
        assertEquals("d".repeat(43), m.path("open_mandate_digest").asText());
        assertEquals(300, m.path("amount_minor").asLong());
        assertEquals(TaskLimits.COUNTERPARTY, m.path("counterparty").asText());
        assertEquals(TASK, m.path("action").path("task_id").asText());
        assertEquals(digest, m.path("action").path("spec_digest").asText());
        assertEquals(List.of(), new Schemas().validate(Schemas.BASE + "difme.mandate.closed.v1.json", m));
        assertEquals(List.of(), new Schemas().validate(TaskLimits.ACTION, m.path("action")));
        assertTrue(Delegation.UUID7.matcher(m.path("mandate_id").asText()).matches());
        assertFalse(TaskLimits.closedId(TASK, 1).equals(TaskLimits.closedId(TASK, 2)), "another hold is another closed mandate");
        // the same task cannot be funded with another amount or from another account meanwhile
        assertEquals(409, status(() -> d.fund("cust-a", KEY, TASK, 11, 301, digest, "p")));
    }

    @Test
    void overTheLimitNothingReachesTheExchangeAndTheMoneyIsFreeAgain() {
        platform.on(CLOSED, 422, "{\"allowed\":false,\"reasons\":[\"over_cumulative_cap\"]}");
        platform.on(RELEASE, 404, "{\"title\":\"no allowed closed mandate\"}");                             // it reserved nothing
        Delegation.Failed f = assertThrows(Delegation.Failed.class, () -> d.fund("cust-a", KEY, TASK, 11, 300, "x", "p"));
        assertEquals(422, f.status);
        assertTrue(f.getMessage().contains("left of your limit"));
        assertEquals(List.of("hold 11 300", "release 11 901"), ledger.log);
        assertEquals("RELEASED", ledger.rows.get(1L).path("state").asText());
        assertTrue(sent("POST " + X + "/v1/tasks/" + TASK + "/fund").isEmpty());

        ledger.limits.clear();
        assertEquals(403, status(() -> d.fund("cust-a", KEY, TASK, 11, 300, "x", "p")));
        assertEquals(2, ledger.log.size(), "no limit: nothing is held");
    }

    @Test
    void anInterruptedFundingGoesOnFromWhereItWas() {
        platform.on("POST " + X + "/v1/tasks/" + TASK + "/fund", 200, "{\"state\":\"FUNDED\"}");
        platform.on(CLOSED, 503, "");
        assertEquals(503, status(() -> d.fund("cust-a", KEY, TASK, 11, 300, "x", "p")));
        assertEquals("HELD", ledger.rows.get(1L).path("state").asText());
        platform.on(CLOSED, 422, "{\"allowed\":false,\"reasons\":[\"nonce_reused\"]}");                     // reserved, the answer was lost
        d.fund("cust-a", KEY, TASK, 11, 300, "x", "p");
        assertEquals("OPEN", ledger.rows.get(1L).path("state").asText());
        assertEquals(List.of("hold 11 300"), ledger.log);
    }

    @Test
    void anUndoIsFinishedBeforeANewAttempt() {
        platform.on("POST " + X + "/v1/tasks/" + TASK + "/fund", 409, "{\"title\":\"the spec changed\"}");
        platform.on(RELEASE, 503, "");
        assertEquals(503, status(() -> d.fund("cust-a", KEY, TASK, 11, 300, "x", "p")));
        assertEquals("RELEASING", ledger.rows.get(1L).path("state").asText());
        assertEquals(0, d.sweep());
        platform.on(RELEASE, 200, "{}");
        platform.on("POST " + X + "/v1/tasks/" + TASK + "/fund", 200, "{\"state\":\"FUNDED\"}");
        d.fund("cust-a", KEY, TASK, 11, 300, "x", "p");
        assertEquals("RELEASED", ledger.rows.get(1L).path("state").asText());
        assertEquals("OPEN", ledger.rows.get(2L).path("state").asText());
        assertEquals(List.of("hold 11 300", "release 11 901", "hold 11 300"), ledger.log);
    }

    @Test
    void theLimitIsSignedOnThePhoneExactlyAsDrafted() throws Exception {
        ledger.limits.clear();
        JsonNode jwk = Jwk.fromKey(DEVICE.getPublic());
        assertEquals(422, status(() -> d.draftLimit("cust-a", jwk, 500, 400, 30)));
        assertEquals(422, status(() -> d.draftLimit("cust-a", jwk, 500, 900, 366)));
        assertEquals(400, status(() -> d.draftLimit("cust-a", JSON.createObjectNode().put("kty", "EC"), 500, 900, 30)));
        assertEquals(422, status(() -> d.draftLimit("cust-a", Jwk.fromKey(AGENT.getPublic()), 500, 900, 30)));

        JsonNode draft = d.draftLimit("cust-a", jwk, 500, 900, 30);
        String id = draft.path("mandate_id").asText();
        ObjectNode m = (ObjectNode) draft.path("mandate");
        assertEquals(TaskLimits.ACTION, m.path("action_schema").asText());
        assertEquals(500, m.path("policy_constraints").path("max_order_minor").asLong());
        assertEquals(Jwk.thumbprint(Jwk.fromKey(AGENT.getPublic())), Jwk.thumbprint(m.path("cnf").path("jwk")));
        assertFalse(m.toString().contains("cust-a"));
        assertEquals(List.of(), new Schemas().validate(Schemas.BASE + "difme.mandate.open.v1.json", m));
        String view = "{\"state\":\"registered\",\"currency\":\"INR\",\"max_order_minor\":500,\"cap_minor\":900,\"spent_minor\":300,\"exp\":" + m.path("exp") + "}";
        platform.on("GET " + M + "/v1/mandates/" + id, 200, view);
        platform.on("POST " + M + "/v1/mandates/open", 201, view);
        ObjectNode wider = m.deepCopy();
        ((ObjectNode) wider.path("policy_constraints")).put("cap_minor", 9_000);
        assertEquals(422, status(() -> d.registerLimit("cust-a", id, Jws.sign(JSON.createObjectNode(), wider, signer(DEVICE)), "e", "a")));
        assertTrue(sent("POST " + M + "/v1/mandates/open").isEmpty());
        assertTrue(d.limit("cust-a").path("limit").isNull(), "a draft is no limit");
        assertEquals(403, status(() -> d.open("cust-a", KEY, b64("{\"alg\":\"ES256\",\"kid\":\"" + KID + "\"}") + "." + b64("{\"open_mandate_id\":\"" + id + "\"}") + ".c2ln")));

        JsonNode l = d.registerLimit("cust-a", id, Jws.sign(JSON.createObjectNode(), m, signer(DEVICE)), "event", "eat").path("limit");
        assertEquals(600, l.path("left_minor").asLong());
        assertEquals("event", sent("POST " + M + "/v1/mandates/open").get(0).path("surface_event").path("event_jws").asText());
        assertEquals(409, status(() -> d.draftLimit("cust-a", jwk, 500, 900, 30)));

        platform.on("POST " + M + "/v1/mandates/" + id + "/revoke", 200, "{}");
        assertTrue(d.revokeLimit("cust-a", id, "event", "eat").path("limit").isNull());
        assertEquals("REVOKED", ledger.limits.get(1L).path("state").asText());
    }

    @Test
    void aLimitRevokedElsewhereIsNoLimit() {
        platform.on("GET " + M + "/v1/mandates/" + MANDATE, 200, "{\"state\":\"revoked\"}");
        assertTrue(d.limit("cust-a").path("limit").isNull());
        assertEquals("REVOKED", ledger.limits.get(1L).path("state").asText());
    }

    @Test
    void aCompletedTaskPaysTheFeeIntoEscrow() {
        ledger.addTaskHold(1, TASK, 11, 77, 300);
        ledger.rows.get(1L).put("state", "OPEN");
        task("SUBMITTED", 0, 0);
        assertEquals(0, d.sweep());
        task("COMPLETED", 250, 0);
        platform.on("GET " + X + "/v1/tasks/" + TASK + "/validations", 200, "[]");
        assertEquals("COMPLETED", d.task("cust-a", TASK).path("task").path("state").asText());
        assertEquals(List.of("release 11 77", "transfer task-" + TASK + "-fee 11->500 250"), ledger.log);
        assertEquals("SETTLED", ledger.rows.get(1L).path("state").asText());
        assertEquals(0, d.sweep());                                                                       // settled once
        assertTrue(sent(RELEASE).isEmpty(), "paid work stays counted against the limit");
    }

    @Test
    void aRejectedTaskCreditsTheSlashedBond() {
        ledger.addTaskHold(1, TASK, 11, 77, 300);
        ledger.rows.get(1L).put("state", "PAYING");                                                       // released before a crash
        task("REJECTED", 0, 40, false);                                                                   // the exchange has not paid it into our account
        assertEquals(0, d.sweep());
        assertTrue(ledger.log.isEmpty());
        assertEquals("PAYING", ledger.rows.get(1L).path("state").asText());
        task("REJECTED", 0, 40);
        assertEquals(1, d.sweep());
        assertEquals(List.of("transfer task-" + TASK + "-bond 500->11 40"), ledger.log);
        assertEquals("payment_reversed", sent(RELEASE).get(0).path("reason").asText());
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
