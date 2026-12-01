package dev.difme.exchange.rails;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Agentic credentials from DIFME's agent PSP (ADR-030 step 6): ShopBot buys for a partner inside the mandate the partner
 * approved with their payment passkey; each purchase gets a network token and a one-time cryptogram from the card
 * network (through the PSP), and the checkout charges that network token. Partners without a mandate at the PSP get
 * the fallback's (simulated) credentials, so the exchange keeps working while partners enrol.
 */
public final class AgentPspCredential implements AgentCredentials {
    private record Issued(Token token, PaymentHub.CardOnFile card) {}

    private final String pspUrl, apiKey, merchantName, merchantId;
    private final Map<Long, String> mandates;            // partner -> mandate id at the agent PSP
    private final AgentCredentials fallback;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Map<String, Issued> issued = new ConcurrentHashMap<>();
    private final Map<String, Boolean> spent = new ConcurrentHashMap<>();

    public AgentPspCredential(String pspUrl, String apiKey, Map<Long, String> mandates, String merchantName, String merchantId, AgentCredentials fallback) {
        this.pspUrl = pspUrl.replaceAll("/+$", "");
        this.apiKey = apiKey;
        this.mandates = new ConcurrentHashMap<>(mandates);
        this.merchantName = merchantName;
        this.merchantId = merchantId;
        this.fallback = fallback;
    }

    /** A partner approved a mandate at the agent PSP (their payment passkey): ShopBot buys for them with it from now on. */
    public void registerMandate(long partnerId, String mandateId) { mandates.put(partnerId, mandateId); }

    /** Partner mandates from "partnerId=mandateId,…". */
    public static Map<Long, String> parseMandates(String spec) {
        Map<Long, String> m = new java.util.HashMap<>();
        if (spec == null) return m;
        for (String e : spec.split(",")) {
            String[] kv = e.strip().split("=", 2);
            if (kv.length == 2 && !kv[0].isBlank() && !kv[1].isBlank()) m.put(Long.parseLong(kv[0].strip()), kv[1].strip());
        }
        return m;
    }

    @Override
    public Token issue(Instruction in, long nowMs) {
        String mandate = mandates.get(in.partnerId());
        if (mandate == null) return fallback.issue(in, nowMs);
        String body = String.format("{\"merchant\":\"%s\",\"merchantId\":\"%s\",\"amount\":\"%d.%02d\",\"channel\":\"api\"}",
                merchantName, merchantId, in.amountMinor() / 100, in.amountMinor() % 100);
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(pspUrl + "/v1/mandates/" + mandate + "/credentials"))
                    .timeout(Duration.ofSeconds(20)).header("Authorization", "Bearer " + apiKey).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) throw new IllegalStateException("agent PSP HTTP " + r.statusCode() + ": " + r.body());
            String token = field(r.body(), "token"), cryptogram = field(r.body(), "cryptogram");
            String mm = field(r.body(), "tokenExpirationMonth"), yyyy = field(r.body(), "tokenExpirationYear"), eci = field(r.body(), "eci");
            if (token == null || cryptogram == null || mm == null || yyyy == null) throw new IllegalStateException("agent PSP: incomplete credential");
            // the checkout passes the credential as a card reference the rails worker charges as a network token
            String ref = "nt:" + token + ":" + mm + yyyy.substring(2) + ":" + (eci == null ? "07" : eci) + ":" + cryptogram;
            Token t = new Token(token, cryptogram, in, nowMs + 15 * 60_000L);
            issued.put(token, new Issued(t, new PaymentHub.CardOnFile(token, mm, yyyy, null, ref)));
            return t;
        } catch (java.io.IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalStateException("agent PSP unreachable: " + e.getMessage(), e);
        }
    }

    private static String field(String json, String name) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(name) + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        return m.find() ? m.group(1) : null;
    }

    @Override
    public boolean redeem(String token, String merchantId, long amountMinor, long nowMs) {
        Issued i = issued.get(token);
        if (i == null) return fallback.redeem(token, merchantId, amountMinor, nowMs);
        // the network checks the credential for real (merchant, amount, single use); this is the exchange's own bookkeeping
        if (nowMs > i.token().expiresAtMs() || !i.token().instruction().merchantId().equals(merchantId) || amountMinor > i.token().instruction().amountMinor()) return false;
        return spent.putIfAbsent(token, Boolean.TRUE) == null;
    }

    @Override
    public void revoke(String token) {
        if (issued.containsKey(token)) spent.put(token, Boolean.TRUE);
        else fallback.revoke(token);
    }

    @Override
    public Optional<Instruction> instructionOf(String token) {
        Issued i = issued.get(token);
        return i != null ? Optional.of(i.token().instruction()) : fallback.instructionOf(token);
    }

    @Override
    public Optional<PaymentHub.CardOnFile> networkCard(String token) {
        return Optional.ofNullable(issued.get(token)).map(Issued::card);
    }
}
