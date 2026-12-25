package dev.difme.railsworker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CustomerBankTest {
    static final ObjectMapper JSON = new ObjectMapper();

    /** Two customers (clients 1 and 2), each with one savings account; account names are the external ids. */
    static final class FakeCbs implements CustomerBank.Cbs {
        final Map<String, Fineract.Account> byName = new HashMap<>();
        final Map<Long, Long> balances = new HashMap<>();        // account id -> minor
        final Map<Long, ArrayNode> payees = new HashMap<>();
        final List<String> transfers = new ArrayList<>();
        long nextPayee = 1;

        FakeCbs() {
            open("cust-a", 11, 1, 500_00);
            open("cust-b", 22, 2, 100_00);
            open("exchange-settlement", 99, 9, 0);
        }

        void open(String name, long id, long client, long bal) {
            byName.put(name, new Fineract.Account(id, client, 1, name, 0));
            balances.put(id, bal);
        }

        public Fineract.Account existing(String name) { return byName.get(name); }

        public JsonNode client(long clientId) { return JSON.createObjectNode().put("id", clientId).put("displayName", "Customer " + clientId); }

        public JsonNode clientAccounts(long clientId) {
            ObjectNode o = JSON.createObjectNode();
            ArrayNode s = o.putArray("savingsAccounts");
            byName.values().stream().filter(a -> a.clientId() == clientId).forEach(a -> {
                ObjectNode n = s.addObject().put("id", a.id()).put("accountNo", "0000" + a.id()).put("productName", "DIFME Wallet");
                n.putObject("currency").put("code", "INR");
                n.putObject("status").put("active", true);
            });
            ArrayNode l = o.putArray("loanAccounts");
            if (clientId == 1) {
                ObjectNode n = l.addObject().put("id", 301).put("accountNo", "000301").put("productName", "Personal loan")
                        .put("originalLoan", 3000.00).put("loanBalance", 2148.5);
                n.putObject("currency").put("code", "INR");
                n.putObject("status").put("active", true);
            }
            return o;
        }

        public JsonNode deposit(long id) {
            ObjectNode o = JSON.createObjectNode().put("id", id).put("depositAmount", 2500.0);
            o.putArray("maturityDate").add(2027).add(12).add(4);
            return o;
        }

        public JsonNode savings(long accountId, boolean txns) {
            ObjectNode o = JSON.createObjectNode().put("id", accountId).put("accountNo", "0000" + accountId).put("savingsAmountOnHold", 10.0);
            o.putObject("currency").put("code", "INR");
            long bal = balances.get(accountId);
            o.putObject("summary").put("accountBalance", bal / 100.0).put("availableBalance", (bal - 1000) / 100.0);
            if (txns) {
                ArrayNode t = o.putArray("transactions");
                ObjectNode d = t.addObject().put("id", 5).put("amount", 500.0).put("runningBalance", 500.0).put("reversed", false);
                d.putArray("date").add(2026).add(12).add(4);
                d.putObject("transactionType").put("deposit", true).put("value", "Deposit");
                ObjectNode r = t.addObject().put("id", 6).put("amount", 1.0).put("reversed", true);
                r.putArray("date").add(2026).add(12).add(5);
                r.putObject("transactionType").put("withdrawal", true);
            }
            return o;
        }

        public JsonNode payees(long clientId) { return payees.computeIfAbsent(clientId, k -> JSON.createArrayNode()); }

        public long addPayee(long clientId, String label, String account, long limit) {
            long id = nextPayee++;
            ((ArrayNode) payees(clientId)).addObject().put("id", id).put("label", label).put("account_name", account).put("limit_minor", Long.toString(limit));
            return id;
        }

        public long transfer(String key, Fineract.Account from, Fineract.Account to, long amount, String note) {
            transfers.add(key + " " + from.id() + "->" + to.id() + " " + amount);
            return transfers.size();
        }
    }

    FakeCbs cbs;
    CustomerBank bank;

    @BeforeEach
    void setUp() {
        cbs = new FakeCbs();
        bank = new CustomerBank(cbs, 1_000_00, Clock.fixed(Instant.parse("2026-12-11T00:00:00Z"), ZoneOffset.UTC));
    }

    @Test
    void identityComesOnlyFromTheHeaderAccount() {
        assertEquals(1, bank.me("cust-a").client_id());
        assertThrows(CustomerBank.NotFound.class, () -> bank.me("nobody"));
        assertThrows(CustomerBank.NotFound.class, () -> bank.me("exchange-settlement"));   // institutions are nobody's login
        assertThrows(CustomerBank.NotFound.class, () -> bank.me("../clients/2"));
        assertThrows(CustomerBank.NotFound.class, () -> bank.me(null));
    }

    @Test
    void accountsUseTheCanonicalBalance() {
        CustomerBank.Accounts a = bank.accounts("cust-a");
        assertEquals(1, a.savings().size());
        CustomerBank.Balance b = a.savings().get(0).balance();
        assertEquals(500_00, b.ledger_minor());
        assertEquals(490_00, b.available_spendable_minor());
        assertEquals(10_00, b.held_minor());
        assertEquals(0, b.overdraft_headroom_minor());
        assertEquals(2148_50, a.loans().get(0).outstanding_minor());
        assertTrue(bank.accounts("cust-b").loans().isEmpty());
    }

    @Test
    void anotherCustomersAccountIsNotFound() {
        assertEquals(1, bank.transactions("cust-a", 11).size());           // the reversed one is left out
        assertEquals("2026-12-04", bank.transactions("cust-a", 11).get(0).date());
        assertThrows(CustomerBank.NotFound.class, () -> bank.transactions("cust-a", 22));
        assertThrows(CustomerBank.NotFound.class, () -> bank.transactions("cust-b", 11));
    }

    @Test
    void payeesAreValidatedAndPerCustomer() {
        CustomerBank.Payee p = bank.addPayee("cust-a", "Ravi", "cust-b", 200_00);
        assertEquals(List.of(p), bank.payees("cust-a"));
        assertTrue(bank.payees("cust-b").isEmpty());
        assertThrows(CustomerBank.Refused.class, () -> bank.addPayee("cust-a", "Ravi again", "cust-b", 100_00));
        assertThrows(CustomerBank.Refused.class, () -> bank.addPayee("cust-b", "Big", "cust-a", 1_000_01));
        assertThrows(CustomerBank.Invalid.class, () -> bank.addPayee("cust-a", "Me", "cust-a", 100));
        assertThrows(CustomerBank.Invalid.class, () -> bank.addPayee("cust-a", "Exch", "exchange-settlement", 100));
        assertThrows(CustomerBank.Invalid.class, () -> bank.addPayee("cust-a", "Ghost", "nobody", 100));
        assertThrows(CustomerBank.Invalid.class, () -> bank.addPayee("cust-a", "a\nb", "cust-b", 100));
    }

    @Test
    void transfersStayWithinTheCustomersAccountsPayeesAndLimits() {
        CustomerBank.Payee p = bank.addPayee("cust-a", "Ravi", "cust-b", 200_00);
        CustomerBank.Transfer t = bank.transfer("cust-a", "key-00000001", 11, p.id(), 150_00, "rent");
        assertEquals(150_00, t.amount_minor());
        assertEquals("bank-1-key-00000001 11->22 15000", cbs.transfers.get(0));      // key scoped to the customer
        assertThrows(CustomerBank.Refused.class, () -> bank.transfer("cust-a", "key-00000002", 11, p.id(), 200_01, ""));   // payee limit
        assertThrows(CustomerBank.NotFound.class, () -> bank.transfer("cust-b", "key-00000003", 22, p.id(), 1_00, ""));    // not b's payee
        assertThrows(CustomerBank.NotFound.class, () -> bank.transfer("cust-b", "key-00000004", 11, 1, 1_00, ""));         // not b's account
        assertThrows(CustomerBank.Invalid.class, () -> bank.transfer("cust-a", "short", 11, p.id(), 1_00, ""));
        assertThrows(CustomerBank.Invalid.class, () -> bank.transfer("cust-a", "key-00000005", 11, p.id(), 0, ""));
        cbs.balances.put(11L, 100_00L);
        assertThrows(CustomerBank.Refused.class, () -> bank.transfer("cust-a", "key-00000006", 11, p.id(), 95_00, ""));    // available 90.00
        assertEquals(1, cbs.transfers.size());
    }

    @Test
    void resourceMapsOutcomesToStatuses() {
        BankResource r = new BankResource();
        r.use(bank);
        assertEquals(401, r.me(null).getStatus());
        assertEquals(404, r.me("nobody").getStatus());
        assertEquals(200, r.accounts("cust-a").getStatus());
        assertEquals(404, r.transactions("cust-a", "22").getStatus());
        assertEquals(404, r.transactions("cust-a", "1 or 1=1").getStatus());
        assertEquals(201, r.addPayee("cust-a", new BankResource.NewPayee("Ravi", "cust-b", 20000L)).getStatus());
        assertEquals(400, r.addPayee("cust-a", new BankResource.NewPayee("Ravi", "cust-b", null)).getStatus());
        assertEquals(422, r.transfer("cust-a", "key-00000009", new BankResource.NewTransfer(11L, 1L, 999_00L, null)).getStatus());
        assertEquals(400, r.transfer("cust-a", null, new BankResource.NewTransfer(11L, 1L, 1_00L, null)).getStatus());
    }
}
