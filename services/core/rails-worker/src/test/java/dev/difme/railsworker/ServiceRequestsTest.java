package dev.difme.railsworker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/** ADR-040: what the bank does with an agent's service request, once, and what it refuses whoever asks. */
class ServiceRequestsTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String GRANT = "01938f2a-7c00-7abc-8def-0123456789ab", YES = "jti-0123456789";
    static final Clock NOW = Clock.fixed(Instant.parse("2026-12-25T00:00:00Z"), ZoneOffset.UTC);

    /** Core banking for customer asha (client 1, savings 101 with 1,000.00), its deposits and its datatable. */
    static final class Core implements CustomerBank.Cbs, ServiceRequests.Desk {
        final Map<Long, ObjectNode> rows = new TreeMap<>();
        final Map<Long, ObjectNode> deposits = new TreeMap<>();
        final List<String> log = new ArrayList<>();
        long balance = 1_000_00;
        String fail = "";
        RuntimeException with;

        private void step(String s) {
            if (s.startsWith(fail) && with != null) {
                RuntimeException e = with;
                with = null;
                throw e;
            }
            log.add(s);
        }

        public Fineract.Account existing(String name) { return name.equals("asha") ? new Fineract.Account(101, 1, 1, name, 0) : null; }
        public JsonNode client(long id) { return null; }
        public JsonNode clientAccounts(long id) {
            ObjectNode o = JSON.createObjectNode();
            ArrayNode l = o.putArray("savingsAccounts");
            l.addObject().put("id", 101).put("accountNo", "000101").putObject("depositType").put("id", 100);
            deposits.values().forEach(d -> l.add(d.deepCopy()));
            return o;
        }
        public JsonNode savings(long id, boolean txns) {
            ObjectNode o = JSON.createObjectNode().put("id", id);
            o.putObject("currency").put("code", "INR");
            o.putObject("summary").put("accountBalance", balance / 100.0).put("availableBalance", balance / 100.0);
            o.put("allowOverdraft", true).put("overdraftLimit", 5000.0);
            if (txns && id == 101) o.putArray("transactions").addObject().put("id", 77).put("amount", 12.5).put("reversed", false);
            return o;
        }
        public JsonNode payees(long id) { return JSON.createArrayNode(); }
        public long addPayee(long c, String l, String a, long m) { throw new UnsupportedOperationException(); }
        public long transfer(String k, Fineract.Account f, Fineract.Account t, long a, String n) { throw new UnsupportedOperationException(); }

        public JsonNode serviceRequests(long c) {
            ArrayNode a = JSON.createArrayNode();
            rows.values().forEach(r -> a.add(r.deepCopy()));
            return a;
        }
        public long addServiceRequest(long c, String id, String verb, String body, String authority) {
            step("row");
            long n = rows.size() + 1;
            rows.put(n, JSON.createObjectNode().put("id", n).put("request_id", id).put("verb", verb).put("body", body).put("authority", authority).put("state", "RECEIVED").put("result", "{}"));
            return n;
        }
        public void setServiceRequest(long c, long row, String state, String result) {
            step("set");
            rows.get(row).put("state", state).put("result", result);
        }
        public long depositProduct() { return 9; }
        public JsonNode deposit(long id) { return deposits.get(id); }
        private void status(long id, String s) { deposits.get(id).putObject("status").put(s, true); }
        public long applyForDeposit(long c, long p, String ext, long account, long amount, int months, boolean renew) {
            step("apply " + account + " " + amount + " " + months + " " + renew);
            long id = 500 + deposits.size();
            ObjectNode d = JSON.createObjectNode().put("id", id).put("accountNo", "000" + id).put("externalId", ext).put("depositAmount", amount / 100.0);
            d.putObject("depositType").put("id", 200);
            d.putArray("maturityDate").add(2027).add(12).add(25);
            deposits.put(id, d);
            status(id, "submittedAndPendingApproval");
            return id;
        }
        public void approveDeposit(long id) { step("approve"); status(id, "approved"); }
        public void activateDeposit(long id) { step("activate"); status(id, "active"); }
        public void dropDeposit(long id) { step("drop"); deposits.remove(id); }
        public void closeDeposit(long id, boolean matured, long to) { step("close " + matured + " " + to); status(id, "closed"); }
        public void updateContact(long c, String email, String mobile) { step("contact " + email + " " + mobile); }
    }

    final Core core = new Core();
    final Map<String, Map<String, String>> cases = new TreeMap<>();
    final CustomerBank bank = new CustomerBank(core, 1, NOW);
    final ServiceRequests desk = new ServiceRequests(bank, core, core, cases::put, NOW);

    static String id(int n) { return "01938f2a-7c00-7abc-9def-%012d".formatted(n); }
    static JsonNode body(String s) {
        try { return JSON.readTree(s.replace('\'', '"')); } catch (java.io.IOException e) { throw new IllegalStateException(e); }
    }
    ServiceRequests.Answer ask(int n, String verb, String b) { return desk.handle("asha", id(n), verb, body(b), GRANT, YES); }

    static final String OPEN = "{'amount_minor':50000,'currency':'INR','tenure_months':12}";

    @Test void aDepositIsOpenedFromTheCustomersMoneyAndClosedBackIntoIt() {
        ServiceRequests.Answer a = ask(1, "open_deposit", OPEN);
        assertEquals("DONE", a.state());
        assertEquals("000500", a.result().path("deposit_ref").asText());
        assertEquals("2027-12-25", a.result().path("matures_on").asText());
        assertEquals(List.of("row", "apply 101 50000 12 false", "approve", "activate", "set"), core.log);
        assertEquals(GRANT + " " + YES, core.rows.get(1L).path("authority").asText());
        assertEquals(a, ask(1, "open_deposit", OPEN));                                  // the same request again: the same answer
        assertEquals(5, core.log.size());
        assertThrows(CustomerBank.Refused.class, () -> ask(1, "open_deposit", OPEN.replace("50000", "60000")));

        // it is a deposit, not money to spend
        CustomerBank.Accounts all = bank.accounts("asha");
        assertEquals(1, all.savings().size());
        assertEquals(new CustomerBank.Deposit(500, "000500", "", "INR", true, 500_00, "2027-12-25"), all.deposits().get(0));
        assertThrows(CustomerBank.NotFound.class, () -> bank.transfer("asha", "key-000001", 500, 1, 1, null));

        assertEquals("no such deposit", ask(2, "close_deposit", "{'deposit_ref':'000101'}").reason());
        assertEquals("DONE", ask(3, "close_deposit", "{'deposit_ref':'000500'}").state());
        assertTrue(core.log.contains("close false 101"));
        assertEquals("the deposit is not open", ask(4, "close_deposit", "{'deposit_ref':'000500'}").reason());
        assertTrue(bank.accounts("asha").deposits().isEmpty());
    }

    @Test void aLostAnswerNeverOpensOrClosesTwice() {
        for (String at : List.of("row", "apply", "approve", "activate", "set")) {
            Core c = new Core();
            c.fail = at;
            c.with = new IllegalStateException("timeout");
            ServiceRequests d = new ServiceRequests(new CustomerBank(c, 1, NOW), c, c, cases::put, NOW);
            assertThrows(IllegalStateException.class, () -> d.handle("asha", id(1), "open_deposit", body(OPEN), GRANT, YES), at);
            assertEquals("DONE", d.handle("asha", id(1), "open_deposit", body(OPEN), GRANT, YES).state(), at);
            assertEquals(1, c.deposits.size(), at);
            assertEquals(1, c.log.stream().filter("activate"::equals).count(), at);
        }
        ask(1, "open_deposit", OPEN);
        core.fail = "set";
        core.with = new IllegalStateException("timeout");
        assertThrows(IllegalStateException.class, () -> ask(2, "close_deposit", "{'deposit_ref':'000500'}"));
        assertEquals("DONE", ask(2, "close_deposit", "{'deposit_ref':'000500'}").state());
        assertEquals(1, core.log.stream().filter(s -> s.startsWith("close")).count());
    }

    @Test void aDepositThatCannotBePaidForLeavesNothing() {
        // 1,000.00 of their own and an overdraft of 5,000.00: the overdraft doesn't count
        assertEquals("not enough available balance", ask(1, "open_deposit", OPEN.replace("50000", "100001")).reason());
        core.fail = "activate";
        core.with = new Fineract.Insufficient("spent meanwhile");
        ServiceRequests.Answer a = ask(2, "open_deposit", OPEN);
        assertEquals("REFUSED", a.state());
        assertTrue(core.deposits.isEmpty());
        assertEquals(a, ask(2, "open_deposit", OPEN));
        assertEquals("the account is in another currency", ask(3, "open_deposit", OPEN.replace("INR", "USD")).reason());
    }

    @Test void theRestIsRecordedAndADisputeReachesTheStaff() {
        assertEquals("DONE", ask(1, "update_contact", "{'email':'a@example.org'}").state());
        assertTrue(core.log.contains("contact a@example.org null"));
        assertEquals("DONE", ask(2, "update_nominee", "{'account_ref':'000101','nominee_name':'R. O\u2019Neil','relationship':'spouse'}").state());
        assertEquals("no such account", ask(3, "update_nominee", "{'account_ref':'000999','nominee_name':'R','relationship':'spouse'}").reason());
        // these two may come without a confirmation
        assertEquals("DONE", desk.handle("asha", id(4), "stop_cheque", body("{'cheque_number':'000123'}"), GRANT, null).state());
        ServiceRequests.Answer d = desk.handle("asha", id(5), "raise_dispute", body("{'transaction_ref':'77','reason':'duplicate','note':'twice'}"), GRANT, null);
        assertEquals("DONE", d.state());
        assertNull(d.reason());
        assertEquals(Map.of("requestId", id(5), "clientId", "1", "transactionRef", "77", "amountMinor", "1250", "reason", "duplicate", "note", "twice"), cases.get(id(5)));
        assertEquals("this transaction is already disputed", ask(6, "raise_dispute", "{'transaction_ref':'77','reason':'other'}").reason());
        assertEquals("no such transaction", ask(7, "raise_dispute", "{'transaction_ref':'78','reason':'other'}").reason());
        assertEquals(1, cases.size());
    }

    @Test void theBankChecksForItselfAndTellsAnAgentNothingOfOthers() {
        for (String verb : List.of("open_deposit", "close_deposit", "update_nominee", "update_contact"))
            assertThrows(CustomerBank.Invalid.class, () -> desk.handle("asha", id(1), verb, body(OPEN), GRANT, null), verb);
        assertThrows(CustomerBank.Invalid.class, () -> ask(1, "sign_document", "{}"));
        assertThrows(CustomerBank.Invalid.class, () -> ask(1, "open_deposit", "{'amount_minor':-1,'currency':'INR','tenure_months':12}"));
        assertThrows(CustomerBank.Invalid.class, () -> ask(1, "raise_dispute", "{'transaction_ref':'77','reason':'other','note':'2345 6789 0123'}"));
        assertThrows(CustomerBank.NotFound.class, () -> desk.handle("someone", id(1), "open_deposit", body(OPEN), GRANT, YES));
        assertTrue(core.rows.isEmpty());
        core.fail = "contact";
        core.with = new Fineract.Rejected("Client with mobileNo `+919800000000` already exists");
        assertEquals("the bank could not accept these details", ask(1, "update_contact", "{'mobile':'+919800000000'}").reason());
        core.fail = "row";
        core.with = new Fineract.Rejected("no table");
        assertThrows(IllegalStateException.class, () -> ask(2, "update_contact", "{'email':'a@example.org'}"));
    }

    /** What goes over the wire, in the names Fineract 1.16.1 and the engine accept. */
    @Test void theCallsToCoreBankingAndTheEngine() throws Exception {
        List<String> seen = new ArrayList<>();
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/", x -> {
            String b = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8), at = x.getRequestMethod() + " " + x.getRequestURI();
            seen.add(at + " " + b.replaceAll("\\d\\d [A-Z][a-z]+ 20\\d\\d", "TODAY"));
            boolean no = at.startsWith("PUT") && at.contains("clients/2");
            byte[] out = (no ? "{\"errors\":[{\"userMessageGlobalisationCode\":\"error.msg.not.authorized\",\"defaultUserMessage\":\"no\"}]}"
                    : at.contains("count?") ? "{\"count\":0}" : at.contains("products") ? "[{\"id\":9,\"name\":\"DIFME term deposit\"}]" : "{\"savingsId\":500}").getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(no ? 403 : 200, out.length);
            x.getResponseBody().write(out);
            x.close();
        });
        s.start();
        try {
            String at = "http://127.0.0.1:" + s.getAddress().getPort();
            Fineract f = new Fineract(at, "u", "p", "default");
            assertEquals(9, f.depositProduct());
            assertEquals(500, f.applyForDeposit(1, 9, id(1), 101, 50_000, 12, false));
            f.applyForDeposit(1, 9, id(2), 101, 50_000, 12, true);
            f.approveDeposit(500);
            f.activateDeposit(500);
            f.dropDeposit(500);
            f.closeDeposit(500, false, 101);
            f.closeDeposit(500, true, 101);
            f.updateContact(1, null, "+919800000000");
            assertThrows(IllegalStateException.class, () -> f.updateContact(2, "a@example.org", null));   // our role, not the request: try again
            new Fluxnova(at, null, "w").openDispute("k-1", Map.of("reason", "other"));
        } finally {
            s.stop(0);
        }
        String dated = "{\"dateFormat\":\"dd MMMM yyyy\",\"locale\":\"en\",", fd = "/api/v1/fixeddepositaccounts";
        assertEquals("POST " + fd + " " + dated + "\"clientId\":1,\"productId\":9,\"externalId\":\"" + id(1) + "\",\"submittedOnDate\":\"TODAY\",\"depositAmount\":\"500.00\","
                + "\"depositPeriod\":12,\"depositPeriodFrequencyId\":2,\"linkAccountId\":101,\"maturityInstructionId\":200,\"transferToSavingsId\":101}", seen.get(1));
        assertTrue(seen.get(2).endsWith("\"maturityInstructionId\":300}"));
        assertEquals("POST " + fd + "/500?command=approve " + dated + "\"approvedOnDate\":\"TODAY\"}", seen.get(3));
        assertEquals("POST " + fd + "/500?command=activate " + dated + "\"activatedOnDate\":\"TODAY\"}", seen.get(4));
        assertEquals("POST " + fd + "/500?command=undoapproval {}", seen.get(5));
        assertEquals("DELETE " + fd + "/500 ", seen.get(6));
        assertEquals("POST " + fd + "/500?command=prematureClose " + dated
                + "\"closedOnDate\":\"TODAY\",\"onAccountClosureId\":200,\"toSavingsAccountId\":101,\"transferDescription\":\"Deposit closed\"}", seen.get(7));
        assertTrue(seen.get(8).startsWith("POST " + fd + "/500?command=close "));
        assertEquals("PUT /api/v1/clients/1 {\"mobileNo\":\"+919800000000\"}", seen.get(9));
        assertEquals("POST /case-definition/key/dispute-case/create {\"businessKey\":\"k-1\",\"variables\":{\"reason\":{\"value\":\"other\",\"type\":\"String\"}}}", seen.get(12));
        assertFalse(seen.get(11).contains("POST"));
    }
}
