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

/** ShopBot with credentials from the agent PSP (ADR-030): a network token charged in place of the card on file. */
class AgentPspCredentialTest {
    @Test
    void networkCredentialFromThePspIsWhatTheCheckoutCharges() throws Exception {
        List<String> asked = new CopyOnWriteArrayList<>();
        HttpServer psp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        psp.createContext("/v1/mandates/", x -> {
            if (x.getRequestMethod().equals("GET")) {
                String id = x.getRequestURI().getPath().substring("/v1/mandates/".length());
                byte[] b = ("{\"mandateId\":\"" + id + "\",\"status\":\"ACTIVE\",\"purchaseType\":\"" + (id.equals("mdt_attended") ? "PURCHASE_HITL" : "PURCHASE_AUTONOMOUS") + "\"}")
                        .getBytes(StandardCharsets.UTF_8);
                x.sendResponseHeaders(200, b.length);
                x.getResponseBody().write(b);
                x.close();
                return;
            }
            asked.add(x.getRequestURI().getPath() + " " + x.getRequestHeaders().getFirst("Authorization") + " " + new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] b = "{\"token\":\"4895370000000012\",\"tokenExpirationMonth\":\"11\",\"tokenExpirationYear\":\"2029\",\"cryptogram\":\"TAVV:AAEC\",\"eci\":\"07\"}".getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, b.length);
            x.getResponseBody().write(b);
            x.close();
        });
        psp.start();
        try {
            var cred = new AgentPspCredential("http://127.0.0.1:" + psp.getAddress().getPort(), "apk_shopbot", Map.of(1000002L, "mdt_p2"),
                    "DIFME marketplace", "HYPERSWITCH", new SimAgentCredential());
            // ShopBot buys unattended: only an autonomous mandate will do
            assertEquals(null, cred.checkMandate("mdt_p2"));
            assertTrue(cred.checkMandate("mdt_attended").contains("attended"), cred.checkMandate("mdt_attended"));
            var in = new AgentCredentialPort.Instruction(new UUID(42, 0), 1000002L, "HYPERSWITCH", 25_000, "INR");
            var t = cred.issue(in, 1000);
            assertEquals("4895370000000012", t.token());
            assertTrue(asked.get(0).startsWith("/v1/mandates/mdt_p2/credentials Bearer apk_shopbot "), asked.get(0));
            assertTrue(asked.get(0).contains("\"amount\":\"250.00\""), asked.get(0));
            assertEquals("nt:4895370000000012:1129:07:TAVV:AAEC", cred.networkCard(t.token()).orElseThrow().ref());
            // a partner without a mandate at the PSP: the simulator's credential, the card on file
            var simT = cred.issue(new AgentCredentialPort.Instruction(new UUID(43, 0), 1000009L, "HYPERSWITCH", 100, "INR"), 1000);
            assertTrue(cred.networkCard(simT.token()).isEmpty());
            assertTrue(cred.instructionOf(simT.token()).isPresent());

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
        } finally {
            psp.stop(0);
        }
    }
}
