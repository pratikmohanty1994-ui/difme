package dev.difme.exchange.rails.partner;

import static org.junit.jupiter.api.Assertions.*;

import dev.difme.exchange.rails.PaymentHub;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.difme.exchange.rails.agent.AgentSignatures;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.Signature;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** OME hands a purchase order to a buying partner's own agent (open loop), with the shopper's address. */
class HttpPartnerAgentsTest {
    static final KeyPair PARTNER = pair(), OPERATOR = pair();
    static final HttpPartnerAgents.OrderSigner EXCHANGE = new HttpPartnerAgents.OrderSigner() {
        public PublicKey publicKey() { return OPERATOR.getPublic(); }

        public byte[] sign(byte[] message) { return ed25519(OPERATOR, message); }
    };

    static KeyPair pair() {
        try { return KeyPairGenerator.getInstance("Ed25519").generateKeyPair(); } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    static byte[] ed25519(KeyPair k, byte[] message) {
        try {
            Signature s = Signature.getInstance("Ed25519");
            s.initSign(k.getPrivate());
            s.update(message);
            return s.sign();
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    static String digest(String body) { return AgentSignatures.contentDigest(body.getBytes(StandardCharsets.UTF_8)); }

    /** What the partner's agent checks before it buys: the order is the exchange's own. Null when it is. */
    static String refused(HttpExchange ex, String body) {
        var h = ex.getRequestHeaders();
        String input = h.getFirst("Signature-Input"), sig = h.getFirst("Signature");
        if (!digest(body).equals(h.getFirst("Content-Digest"))) return "digest";
        String base = "\"@method\": POST\n\"@target-uri\": http://" + h.getFirst("Host") + "/v1/purchases\n\"content-digest\": " + digest(body)
                + "\n\"idempotency-key\": " + h.getFirst("Idempotency-Key") + "\n\"@signature-params\": " + input.substring("order=".length());
        try {
            Signature s = Signature.getInstance("Ed25519");
            s.initVerify(OPERATOR.getPublic());
            s.update(base.getBytes(StandardCharsets.UTF_8));
            return s.verify(Base64.getDecoder().decode(sig.substring("order=:".length(), sig.length() - 1))) ? null : "signature";
        } catch (GeneralSecurityException e) { return e.toString(); }
    }

    /** The agent's signature on its answer to one order. */
    static void sign(HttpExchange ex, int status, byte[] answer, String order, String key, KeyPair with) {
        String d = AgentSignatures.contentDigest(answer);
        String params = "(\"@status\" \"content-digest\" \"content-digest\";req \"idempotency-key\";req);created=1;keyid=\"" + SignedOrders.keyId(with.getPublic())
                + "\";alg=\"ed25519\";tag=\"difme-purchase-answer\"";
        String base = "\"@status\": " + status + "\n\"content-digest\": " + d + "\n\"content-digest\";req: " + digest(order) + "\n\"idempotency-key\";req: " + key
                + "\n\"@signature-params\": " + params;
        ex.getResponseHeaders().add("Content-Digest", d);
        ex.getResponseHeaders().add("Signature-Input", "answer=" + params);
        ex.getResponseHeaders().add("Signature", "answer=:" + Base64.getEncoder().encodeToString(ed25519(with, base.getBytes(StandardCharsets.UTF_8))) + ":");
    }

    static KeyPair pair(int seed) throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("Ed25519");
        g.initialize(java.security.spec.NamedParameterSpec.ED25519, new java.security.SecureRandom() {   // its 32 bytes become the private key
            @Override public void nextBytes(byte[] b) { java.util.Arrays.fill(b, (byte) seed); }
        });
        return g.generateKeyPair();
    }

    /** The same order and answer as a partner's side is tested on (services/scheme-sim/internal/purchaseorder). */
    @Test
    void agreesWithThePartnersSideOnOneVector() throws Exception {
        var v = new java.util.Properties();
        try (var in = getClass().getResourceAsStream("/purchase-order.properties")) { v.load(in); }
        KeyPair exchange = pair(1), agent = pair(2);
        byte[] order = v.getProperty("order").getBytes(StandardCharsets.UTF_8), answer = v.getProperty("answer").getBytes(StandardCharsets.UTF_8);
        String key = v.getProperty("order.Idempotency-Key");
        var headers = SignedOrders.order(URI.create(v.getProperty("url")), order, key, 1_800_000_000L, new HttpPartnerAgents.OrderSigner() {
            public PublicKey publicKey() { return exchange.getPublic(); }

            public byte[] sign(byte[] message) { return ed25519(exchange, message); }
        });
        assertEquals(4, headers.size());
        headers.forEach((name, value) -> assertEquals(v.getProperty("order." + name), value, name));
        assertNull(SignedOrders.wrong(200, n -> v.getProperty("answer." + n), answer, order, key, agent.getPublic()));
        assertNotNull(SignedOrders.wrong(200, n -> v.getProperty("answer." + n), answer, order, key, exchange.getPublic()));
    }

    /** Only the agent's own answer to this very order counts; anything else is no answer, never "bought" and not yet a decline. */
    @Test
    void anAnswerTheAgentDidNotSignIsNoAnswer() throws Exception {
        AtomicReference<String> how = new AtomicReference<>();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/v1/purchases", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8), key = ex.getRequestHeaders().getFirst("Idempotency-Key");
            int status = how.get().equals("declined") ? 409 : 200;
            byte[] out = "{\"responseCode\":\"00\"}".getBytes(StandardCharsets.UTF_8);
            switch (how.get()) {
                case "unsigned" -> { }
                case "other key" -> sign(ex, status, out, body, key, OPERATOR);
                case "other order" -> sign(ex, status, out, body, "another", PARTNER);
                case "other goods" -> sign(ex, status, out, body + " ", key, PARTNER);
                case "other status" -> sign(ex, 409, out, body, key, PARTNER);
                case "other answer" -> sign(ex, status, "{\"responseCode\":\"05\"}".getBytes(StandardCharsets.UTF_8), body, key, PARTNER);
                default -> sign(ex, status, out, body, key, PARTNER);
            }
            ex.sendResponseHeaders(status, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        srv.start();
        try {
            HttpPartnerAgents agents = new HttpPartnerAgents((o, now) -> fail("not inside"), () -> EXCHANGE);
            agents.register(7, URI.create("http://127.0.0.1:" + srv.getAddress().getPort()), PARTNER.getPublic());
            var order = new PartnerAgentPort.PurchaseOrder(new UUID(3, 0), 3, 7, "M", 100, "INR", null, null);
            for (String h : List.of("unsigned", "other key", "other order", "other goods", "other status", "other answer")) {
                how.set(h);
                assertThrows(PaymentHub.Unfinished.class, () -> agents.buy(order, 1_000), h);
            }
            how.set("signed");
            assertTrue(agents.buy(order, 2_000).bought());
            how.set("declined");
            assertEquals("91", agents.buy(order, 2_000).responseCode());
        } finally {
            srv.stop(0);
        }
    }

    @Test
    void ordersGoToThePartnersOwnAgentOthersStayInside() throws Exception {
        AtomicReference<String> body = new AtomicReference<>(), key = new AtomicReference<>();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/v1/purchases", ex -> {
            body.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            key.set(ex.getRequestHeaders().getFirst("Idempotency-Key"));
            assertNull(refused(ex, body.get()));
            byte[] out = "{\"responseCode\":\"00\",\"reference\":\"ord_1\"}".getBytes(StandardCharsets.UTF_8);
            sign(ex, 200, out, body.get(), key.get(), PARTNER);
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        srv.start();
        try {
            AtomicReference<PartnerAgentPort.PurchaseOrder> inside = new AtomicReference<>();
            HttpPartnerAgents agents = new HttpPartnerAgents((o, now) -> { inside.set(o); return new PartnerAgentPort.PurchaseResult("00", "inside"); }, () -> EXCHANGE);
            agents.register(7, URI.create("http://127.0.0.1:" + srv.getAddress().getPort() + "/"), PARTNER.getPublic());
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
            HttpPartnerAgents agents = new HttpPartnerAgents((o, now) -> fail("not inside"), () -> EXCHANGE);
            agents.register(7, URI.create("http://127.0.0.1:" + mute.getAddress().getPort()), PARTNER.getPublic());
            var order = new PartnerAgentPort.PurchaseOrder(new UUID(2, 0), 2, 7, "M", 100, "INR", null, null);
            assertThrows(PaymentHub.Unfinished.class, () -> agents.buy(order, 1_000));
            assertThrows(PaymentHub.Unfinished.class, () -> agents.buy(order, 1_000 + HttpPartnerAgents.PATIENCE_MS - 1));
            assertEquals("91", agents.buy(order, 1_000 + HttpPartnerAgents.PATIENCE_MS).responseCode());
        } finally {
            mute.stop(0);
        }
        // an agent that can't be reached: a decline the failover passes on
        HttpPartnerAgents gone = new HttpPartnerAgents((o, now) -> fail("not inside"), () -> EXCHANGE);
        gone.register(7, URI.create("http://127.0.0.1:1"), PARTNER.getPublic());
        assertEquals("91", gone.buy(new PartnerAgentPort.PurchaseOrder(new UUID(1, 0), 1, 7, "M", 100, "INR", null, null), 0).responseCode());
        assertThrows(IllegalArgumentException.class, () -> gone.register(9, URI.create("ftp://x"), PARTNER.getPublic()));
        assertThrows(IllegalArgumentException.class, () -> gone.register(9, URI.create("https://u:p@x.example"), PARTNER.getPublic()));
        assertThrows(IllegalArgumentException.class, () -> gone.register(9, URI.create("https://x.example"), null));
        assertFalse(new PartnerAgentPort.ShipTo("x", List.of("y"), "z", null, "1", "India", null).valid());
    }
}
