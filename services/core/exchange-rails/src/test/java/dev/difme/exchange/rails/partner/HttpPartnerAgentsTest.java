package dev.difme.exchange.rails.partner;

import static org.junit.jupiter.api.Assertions.*;

import dev.difme.exchange.rails.PaymentHub;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** OME hands a purchase order to a buying partner's own agent (open loop), with the shopper's address. */
class HttpPartnerAgentsTest {
    @Test
    void ordersGoToThePartnersOwnAgentOthersStayInside() throws Exception {
        AtomicReference<String> body = new AtomicReference<>(), key = new AtomicReference<>();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/v1/purchases", ex -> {
            body.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            key.set(ex.getRequestHeaders().getFirst("Idempotency-Key"));
            byte[] out = "{\"responseCode\":\"00\",\"reference\":\"ord_1\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        srv.start();
        try {
            AtomicReference<PartnerAgentPort.PurchaseOrder> inside = new AtomicReference<>();
            HttpPartnerAgents agents = new HttpPartnerAgents((o, now) -> { inside.set(o); return new PartnerAgentPort.PurchaseResult("00", "inside"); });
            agents.register(7, URI.create("http://127.0.0.1:" + srv.getAddress().getPort() + "/"));
            var ship = new PartnerAgentPort.ShipTo("A \"Shopper\"", List.of("12 MG Road", "Flat 4"), "Bengaluru", "KA", "560001", "IN", null);
            assertTrue(ship.valid());
            UUID ins = new UUID(42, 0);
            var basket = new PartnerAgentPort.Basket(List.of(new PartnerAgentPort.Basket.Item("p11", null, 1)), List.of("WEAR500"));
            assertTrue(basket.valid());
            var r = agents.buy(new PartnerAgentPort.PurchaseOrder(ins, 42, 7, "HYPERSWITCH", 16000, "INR", ship, basket), 0);
            assertTrue(r.bought());
            assertEquals("ord_1", r.reference());
            assertEquals(ins + "-7", key.get());
            assertTrue(body.get().contains("\"recipient\":\"A \\\"Shopper\\\"\""), body.get());
            assertTrue(body.get().contains("\"addressLine\":[\"12 MG Road\",\"Flat 4\"]") && body.get().contains("\"postalCode\":\"560001\""), body.get());
            assertTrue(body.get().endsWith(",\"items\":[{\"id\":\"p11\",\"url\":null,\"quantity\":1}],\"discountCodes\":[\"WEAR500\"]}"), body.get());
            assertNull(inside.get());

            // a partner without its own agent: the agents inside DIFME
            assertEquals("inside", agents.buy(new PartnerAgentPort.PurchaseOrder(ins, 42, 8, "HYPERSWITCH", 16000, "INR", ship, null), 0).reference());
            assertEquals(8, inside.get().partnerId());
        } finally {
            srv.stop(0);
        }
        // an agent that took the order and gave no answer may have bought: asked again, a decline only when its time is over
        HttpServer mute = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mute.createContext("/v1/purchases", ex -> { ex.getRequestBody().readAllBytes(); ex.close(); });
        mute.start();
        try {
            HttpPartnerAgents agents = new HttpPartnerAgents((o, now) -> fail("not inside"));
            agents.register(7, URI.create("http://127.0.0.1:" + mute.getAddress().getPort()));
            var order = new PartnerAgentPort.PurchaseOrder(new UUID(2, 0), 2, 7, "M", 100, "INR", null, null);
            assertThrows(PaymentHub.Unfinished.class, () -> agents.buy(order, 1_000));
            assertThrows(PaymentHub.Unfinished.class, () -> agents.buy(order, 1_000 + HttpPartnerAgents.PATIENCE_MS - 1));
            assertEquals("91", agents.buy(order, 1_000 + HttpPartnerAgents.PATIENCE_MS).responseCode());
        } finally {
            mute.stop(0);
        }
        // an agent that can't be reached: a decline the failover passes on
        HttpPartnerAgents gone = new HttpPartnerAgents((o, now) -> fail("not inside"));
        gone.register(7, URI.create("http://127.0.0.1:1"));
        assertEquals("91", gone.buy(new PartnerAgentPort.PurchaseOrder(new UUID(1, 0), 1, 7, "M", 100, "INR", null, null), 0).responseCode());
        assertThrows(IllegalArgumentException.class, () -> gone.register(9, URI.create("ftp://x")));
        assertFalse(new PartnerAgentPort.ShipTo("x", List.of("y"), "z", null, "1", "India", null).valid());
    }
}
