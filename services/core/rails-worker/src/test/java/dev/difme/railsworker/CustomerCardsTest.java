package dev.difme.railsworker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A customer sees and changes only the cards on their own accounts. */
class CustomerCardsTest {
    final DelegationTest.FakePlatform issuer = new DelegationTest.FakePlatform();
    final BankResource bank = new BankResource();
    final CustomerBank accounts = new CustomerBank(new CustomerBankTest.FakeCbs(), 1, Clock.systemUTC());

    @BeforeEach
    void theirAccounts() {
        bank.issuerUrl = "http://issuer";
        bank.use(accounts);
        bank.use(issuer);
        for (var s : accounts.accounts("cust-a").savings())
            issuer.on("GET http://issuer/v1/accounts/" + s.id() + "/cards", 200, """
                    {"cards":[{"id":"card-%d","last4":"4242","expiry":"3112","status":"ACTIVE","delivery":"POSTED","activationDue":true,"replaced":false,
                    "pushTopic":"difme-card-ABC","pan":"4375510000004242"}]}""".formatted(s.id()));
        for (var l : accounts.accounts("cust-a").loans())
            issuer.on("GET http://issuer/v1/loans/" + l.id() + "/cards", 200, """
                    {"cards":[{"id":"credit-1","last4":"7777","expiry":"3112","status":"ACTIVE","activationDue":false,"replaced":false,"pushTopic":"difme-card-DEF",
                    "credit":{"limitMinor":100000,"openToBuyMinor":70000,"bill":{"amountMinor":25000,"minimumDueMinor":10000,"dueDate":"2027-01-09"}}}]}""");
    }

    @Test
    void theCardsOnTheirOwnAccounts() {
        long id = accounts.accounts("cust-a").savings().getFirst().id();
        var r = bank.cards("cust-a");
        assertEquals(200, r.getStatus());
        String body = r.getEntity().toString();
        assertTrue(body.contains("\"id\":\"card-" + id + "\",\"account_id\":" + id) && body.contains("\"activation_due\":true") && body.contains("difme-card-ABC"), body);
        assertTrue(body.contains("\"product\":\"CREDIT\",\"id\":\"credit-1\",\"account_id\":301") && body.contains(
                "\"credit\":{\"limit_minor\":100000,\"left_minor\":70000,\"bill\":{\"amount_minor\":25000,\"minimum_due_minor\":10000,\"due_on\":\"2027-01-09\"}}"), body);
        assertFalse(body.contains("4375510000004242"), body);
        assertEquals(401, bank.cards(null).getStatus());
        assertEquals(404, bank.cards("nobody").getStatus());
        issuer.on("GET http://issuer/v1/accounts/" + id + "/cards", 502, "{}");
        assertEquals(503, bank.cards("cust-a").getStatus());
    }

    @Test
    void activatesAndBlocksTheirOwn() {
        String id = "card-" + accounts.accounts("cust-a").savings().getFirst().id(), at = "http://issuer/v1/cards/" + id;
        for (int[] s : new int[][] {{200, 204}, {400, 409}, {502, 503}}) {
            issuer.on("POST " + at + "/activate", s[0], "{}");
            assertEquals(s[1], bank.activateCard("cust-a", id).getStatus());
        }
        issuer.on("PUT " + at + "/status", 200, "{}");
        issuer.on("PUT http://issuer/v1/cards/credit-1/status", 200, "{}");
        assertEquals(204, bank.blockCard("cust-a", "credit-1").getStatus());
        for (var other : accounts.accounts("cust-b").savings()) issuer.on("GET http://issuer/v1/accounts/" + other.id() + "/cards", 200, "{\"cards\":[]}");
        assertEquals(404, bank.blockCard("cust-b", "credit-1").getStatus());
        assertEquals(204, bank.blockCard("cust-a", id).getStatus());
        assertEquals("PUT " + at + "/status {\"status\":\"BLOCKED\"}", issuer.calls.getLast());
        issuer.calls.clear();
        assertEquals(404, bank.activateCard("cust-a", "card-of-another").getStatus());
        assertEquals(404, bank.blockCard("cust-a", "../" + id).getStatus());
        assertEquals(401, bank.blockCard("", id).getStatus());
        assertTrue(issuer.calls.stream().allMatch(c -> c.startsWith("GET ")), issuer.calls.toString());
    }
}
