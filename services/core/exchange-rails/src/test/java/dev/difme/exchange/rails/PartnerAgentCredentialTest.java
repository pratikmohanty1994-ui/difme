package dev.difme.exchange.rails;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import dev.difme.exchange.rails.hub.HubCheckout;
import dev.difme.exchange.rails.sim.SimAgentCredential;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/** OME's credentials from the buying partner's own agent (ADR-031): a network token charged in place of the card on file. */
class PartnerAgentCredentialTest {
    @Test
    void networkCredentialFromThePartnersAgentIsWhatTheCheckoutCharges() throws Exception {
        List<String> asked = new CopyOnWriteArrayList<>();
        HttpServer agent = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        agent.createContext("/v1/partners/", x -> {
            String path = x.getRequestURI().getPath();
            asked.add(path + " " + x.getRequestHeaders().getFirst("Authorization") + " " + new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            int status = 200;
            String out = "{\"credentialRef\":\"crd_1\",\"token\":\"4895370000000012\",\"tokenExpirationMonth\":\"11\",\"tokenExpirationYear\":\"2029\",\"cryptogram\":\"TAVV:AAEC\",\"eci\":\"07\"}";
            if (path.startsWith("/v1/partners/1000009/")) { status = 409; out = "{\"code\":\"no_mandate\"}"; }
            if (path.startsWith("/v1/partners/1000010/")) { status = 404; out = "{\"code\":\"no_partner_agent\"}"; }
            if (path.startsWith("/v1/partners/1000011/")) { status = 403; out = "{\"code\":\"agent_paused\"}"; }
            byte[] b = out.getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(status, b.length);
            x.getResponseBody().write(b);
            x.close();
        });
        agent.start();
        try {
            var cred = new PartnerAgentCredential("http://127.0.0.1:" + agent.getAddress().getPort() + "/", "DIFME marketplace", "HYPERSWITCH", new SimAgentCredential());
            var in = new AgentCredentialPort.Instruction(new UUID(42, 0), 1000002L, "HYPERSWITCH", 25_000, "INR");
            var t = cred.issue(in, 1000);
            assertEquals("4895370000000012", t.token());
            // OME sends no key: the partner's agent holds it
            assertTrue(asked.get(0).startsWith("/v1/partners/1000002/credentials null "), asked.get(0));
            assertTrue(asked.get(0).contains("\"amountMinor\":25000") && asked.get(0).contains("\"merchant\":\"DIFME marketplace\""), asked.get(0));
            assertEquals("nt:4895370000000012:1129:07:TAVV:AAEC", cred.networkCard(t.token()).orElseThrow().ref());
            // a partner whose agent has no mandate yet, or no agent here: the simulator's credential, the card on file
            for (long p : new long[] {1000009L, 1000010L}) {
                var simT = cred.issue(new AgentCredentialPort.Instruction(new UUID(43, p), p, "HYPERSWITCH", 100, "INR"), 1000);
                assertTrue(cred.networkCard(simT.token()).isEmpty());
                assertTrue(cred.instructionOf(simT.token()).isPresent());
            }
            // the partner paused its agent: that purchase fails (the failover moves on), no fallback
            var ex = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                    () -> cred.issue(new AgentCredentialPort.Instruction(new UUID(44, 0), 1000011L, "HYPERSWITCH", 100, "INR"), 1000));
            assertTrue(ex.getMessage().contains("agent_paused"), ex.getMessage());
            var rails = new dev.difme.exchange.rails.sim.SimRails();
            rails.useAgentPsp(cred);
            assertEquals("05", new dev.difme.exchange.rails.partner.InDifmePartnerAgents(rails).buy(new dev.difme.exchange.rails.partner.PartnerAgentPort.PurchaseOrder(
                    new UUID(44, 0), 44, 1000011L, "HYPERSWITCH", 100, "INR", null, null), 1000).responseCode());

            List<PaymentHub.CardOnFile> charged = new CopyOnWriteArrayList<>();
            PaymentHub hub = new PaymentHub() {
                public Outcome deposit(String id, String account, long amountMinor) { return null; }
                public Outcome transfer(String id, String from, String to, long amountMinor, String note) { return null; }
                public Outcome payCard(String id, String merchant, long amountMinor, CardOnFile card) { charged.add(card); return new Outcome("SETTLED", id); }
                public Outcome refundCard(String refundId, String paymentId, String merchant, long amountMinor, String reason) { return null; }
            };
            var checkout = new HubCheckout(cred, hub, Map.of(HubCheckout.ANY_PARTNER, new PaymentHub.CardOnFile("4375510000000015", "12", "2030", "123", "p")));
            var r = checkout.authorize(new MerchantCheckoutPort.Authorization("000001", t.token(), "HYPERSWITCH", 25_000, "INR"), 2000);
            assertEquals("00", r.responseCode());
            assertEquals("nt:4895370000000012:1129:07:TAVV:AAEC", charged.get(0).ref());
            assertFalse(cred.redeem(t.token(), "HYPERSWITCH", 25_000, 3000));     // spent
            // the outcome goes back to the partner's agent (its standing mandate counts the purchase)
            cred.confirm(t.token(), true);
            assertTrue(asked.stream().anyMatch(a -> a.startsWith("/v1/partners/1000002/credentials/crd_1/confirmation null {\"status\":\"APPROVED\"}")), asked.toString());
        } finally {
            agent.stop(0);
        }
    }
}
