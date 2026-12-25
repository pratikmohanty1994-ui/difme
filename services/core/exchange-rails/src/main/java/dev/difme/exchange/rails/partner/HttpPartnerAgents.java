package dev.difme.exchange.rails.partner;

import dev.difme.exchange.rails.PaymentHub;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Buying partners' agents outside DIFME (open loop): a partner registers its agent's URL and OME POSTs each purchase
 * order to {@code <url>/v1/purchases}; partners without a URL are served by the fallback (the agents inside DIFME).
 *
 * <p>Request: {@code {instruction, auctionId, partnerId, merchantId, amountMinor, currency, shipTo{recipient,
 * addressLine[], city, region, postalCode, country, phone}, items[{id, url, quantity}], discountCodes[]}} with {@code Idempotency-Key: <instruction>-<partner>}, so a
 * retried order is not bought twice. Answer: {@code {responseCode, reference}} ("00" bought). An agent that can't be
 * connected to, or any non-2xx answer, is a decline ("91", issuer or switch inoperative), which the failover passes to the
 * next partner. An order that was sent but not answered may have been bought: it is asked for again with the same key, and
 * is a decline only {@link #PATIENCE_MS} after it was first sent. The agent must cancel what it could not confirm by then.
 */
public final class HttpPartnerAgents implements PartnerAgentPort {
    static final long PATIENCE_MS = 120_000;

    private final Map<Long, URI> agents = new ConcurrentHashMap<>();
    /** Idempotency key -> when an order without an answer was first sent. */
    private final Map<String, Long> unanswered = new ConcurrentHashMap<>();
    private final PartnerAgentPort fallback;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public HttpPartnerAgents(PartnerAgentPort fallback) { this.fallback = fallback; }

    /** The partner's agent runs at this URL (http or https) from now on. */
    public void register(long partnerId, URI url) {
        if (!"https".equals(url.getScheme()) && !"http".equals(url.getScheme())) throw new IllegalArgumentException("http(s) URL required");
        agents.put(partnerId, URI.create(url.toString().replaceAll("/+$", "")));
    }

    public void unregister(long partnerId) { agents.remove(partnerId); }

    @Override
    public PurchaseResult buy(PurchaseOrder o, long nowMs) {
        URI base = agents.get(o.partnerId());
        if (base == null) return fallback.buy(o, nowMs);
        String key = o.instruction() + "-" + o.partnerId();
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base + "/v1/purchases")).timeout(Duration.ofSeconds(30))
                    .header("content-type", "application/json").header("Idempotency-Key", key)
                    .POST(HttpRequest.BodyPublishers.ofString(json(o))).build(), HttpResponse.BodyHandlers.ofString());
            unanswered.remove(key);
            if (r.statusCode() / 100 != 2) return new PurchaseResult("91", "partner agent HTTP " + r.statusCode());
            String rc = field(r.body(), "responseCode");
            return new PurchaseResult(rc == null ? "91" : rc, field(r.body(), "reference"));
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
