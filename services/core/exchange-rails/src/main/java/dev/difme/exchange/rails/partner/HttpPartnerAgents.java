package dev.difme.exchange.rails.partner;

import dev.difme.exchange.rails.PaymentHub;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Buying partners' agents outside DIFME (open loop): a partner registers its agent's URL and public key, and OME POSTs each
 * purchase order to {@code <url>/v1/purchases}; both sides sign ({@link SignedOrders}); partners without a URL are served by the fallback (the agents inside DIFME).
 *
 * <p>Request: {@code {instruction, auctionId, partnerId, merchantId, amountMinor, currency, shipTo{recipient,
 * addressLine[], city, region, postalCode, country, phone}, items[{id, url, quantity}], discountCodes[]}} with {@code Idempotency-Key: <instruction>-<partner>}, so a
 * retried order is not bought twice. Answer: {@code {responseCode, reference}} ("00" bought). An agent that can't be
 * connected to, or any signed non-2xx answer, is a decline ("91", issuer or switch inoperative), which the failover passes to the
 * next partner. An order that was sent but not answered, or whose answer the agent did not sign, may have been bought: it is asked for again with the same key, and
 * is a decline only {@link #PATIENCE_MS} after it was first sent. The agent must cancel what it could not confirm by then.
 */
public final class HttpPartnerAgents implements PartnerAgentPort {
    static final long PATIENCE_MS = 120_000;

    /** The exchange's operator key, which signs the orders. */
    public interface OrderSigner {
        PublicKey publicKey();

        byte[] sign(byte[] message) throws java.io.IOException;
    }

    private record Agent(URI url, PublicKey key) {}

    private final Map<Long, Agent> agents = new ConcurrentHashMap<>();
    /** Idempotency key -> when an order without an answer was first sent. */
    private final Map<String, Long> unanswered = new ConcurrentHashMap<>();
    private final PartnerAgentPort fallback;
    private final Supplier<OrderSigner> signer;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public HttpPartnerAgents(PartnerAgentPort fallback, Supplier<OrderSigner> signer) {
        this.fallback = fallback;
        this.signer = signer;
    }

    /** The partner's agent runs at this URL (http or https) from now on and signs with this Ed25519 key. */
    public void register(long partnerId, URI url, PublicKey key) {
        if (key == null || !"EdDSA".equals(key.getAlgorithm()) || key.getEncoded().length != 44) throw new IllegalArgumentException("Ed25519 key required");
        if (url.getHost() == null || url.getRawUserInfo() != null || url.getRawQuery() != null || url.getRawFragment() != null) throw new IllegalArgumentException("a plain URL required");
        if (!"https".equals(url.getScheme()) && !"http".equals(url.getScheme())) throw new IllegalArgumentException("http(s) URL required");
        agents.put(partnerId, new Agent(URI.create(url.toString().replaceAll("/+$", "")), key));
    }

    public void unregister(long partnerId) { agents.remove(partnerId); }

    @Override
    public PurchaseResult buy(PurchaseOrder o, long nowMs) {
        Agent agent = agents.get(o.partnerId());
        if (agent == null) return fallback.buy(o, nowMs);
        String key = o.instruction() + "-" + o.partnerId();
        byte[] body = json(o).getBytes(StandardCharsets.UTF_8);
        HttpRequest.Builder q = HttpRequest.newBuilder(URI.create(agent.url() + "/v1/purchases")).timeout(Duration.ofSeconds(30))
                .header("content-type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body));
        try {
            SignedOrders.order(URI.create(agent.url() + "/v1/purchases"), body, key, System.currentTimeMillis() / 1000, signer.get()).forEach(q::header);
        } catch (java.io.IOException e) {     // our own trouble, not the partner's: not sent, and no decline of theirs
            throw new PaymentHub.Unfinished("order " + key + " could not be signed yet", e);
        }
        try {
            HttpResponse<byte[]> a = http.send(q.build(), HttpResponse.BodyHandlers.ofByteArray());
            String wrong = SignedOrders.wrong(a.statusCode(), n -> a.headers().firstValue(n).orElse(null), a.body(), body, key, agent.key());
            if (wrong != null) return noAnswer(key, nowMs, new java.io.IOException("HTTP " + a.statusCode() + " that is not the agent's answer: " + wrong));
            unanswered.remove(key);
            if (a.statusCode() / 100 != 2) return new PurchaseResult("91", "partner agent HTTP " + a.statusCode());
            String text = new String(a.body(), StandardCharsets.UTF_8), rc = field(text, "responseCode");
            return new PurchaseResult(rc == null ? "91" : rc, field(text, "reference"));
        } catch (java.net.ConnectException | java.net.http.HttpConnectTimeoutException e) {
            if (!unanswered.containsKey(key)) return new PurchaseResult("91", "partner agent unreachable: " + e.getMessage());   // it never got the order
            return noAnswer(key, nowMs, e);
        } catch (java.io.IOException e) {
            return noAnswer(key, nowMs, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return noAnswer(key, nowMs, e);
        }
    }

    private PurchaseResult noAnswer(String key, long nowMs, Exception e) {
        long first = unanswered.computeIfAbsent(key, k -> nowMs);
        if (nowMs - first < PATIENCE_MS) throw new PaymentHub.Unfinished("partner agent has not answered order " + key + " yet", e);
        unanswered.remove(key);
        return new PurchaseResult("91", "partner agent gave no answer in time: " + e.getMessage());
    }

    static String json(PurchaseOrder o) {
        StringBuilder b = new StringBuilder("{");
        b.append("\"instruction\":").append(q(o.instruction().toString())).append(",\"auctionId\":").append(o.auctionId())
                .append(",\"partnerId\":").append(o.partnerId()).append(",\"merchantId\":").append(q(o.merchantId()))
                .append(",\"amountMinor\":").append(o.amountMinor()).append(",\"currency\":").append(q(o.currency()));
        ShipTo s = o.shipTo();
        if (s != null) {
            b.append(",\"shipTo\":{\"recipient\":").append(q(s.recipient())).append(",\"addressLine\":[");
            for (int i = 0; s.addressLine() != null && i < s.addressLine().size(); i++) b.append(i > 0 ? "," : "").append(q(s.addressLine().get(i)));
            b.append("],\"city\":").append(q(s.city())).append(",\"region\":").append(q(s.region())).append(",\"postalCode\":").append(q(s.postalCode()))
                    .append(",\"country\":").append(q(s.country())).append(",\"phone\":").append(q(s.phone())).append('}');
        }
        Basket k = o.basket();
        if (k != null) {
            b.append(",\"items\":[");
            for (int i = 0; i < k.items().size(); i++) {
                Basket.Item it = k.items().get(i);
                b.append(i > 0 ? "," : "").append("{\"id\":").append(q(it.id())).append(",\"url\":").append(q(it.url())).append(",\"quantity\":")
                        .append(it.quantity()).append('}');
            }
            b.append("],\"discountCodes\":[");
            for (int i = 0; k.discountCodes() != null && i < k.discountCodes().size(); i++) b.append(i > 0 ? "," : "").append(q(k.discountCodes().get(i)));
            b.append(']');
        }
        return b.append('}').toString();
    }

    private static String q(String s) {
        if (s == null) return "null";
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                default -> { if (c < 0x20) b.append(String.format("\\u%04x", (int) c)); else b.append(c); }
            }
        }
        return b.append('"').toString();
    }

    private static String field(String json, String name) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(name) + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        return m.find() ? m.group(1) : null;
    }
}
