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
 * Agentic credentials from the buying partner's own agent (ADR-030 6b, ADR-031): for each awarded purchase OME asks the
 * partner's agent (the partner-agent module inside DIFME, closed loop) for one single-use network credential, which the
 * agent gets from its agent PSP under the partner's autonomous mandate; OME's checkout charges that network token. OME
 * never holds a partner agent's key or mandate. Partners whose agent has no mandate yet (404 / 409 from the partner
 * agent) get the fallback's (simulated) credentials, so the exchange keeps working while partners enrol. A refusal by
 * the partner's own controls or the network (403 daily_cap, agent_paused, merchant_not_in_mandate, ...) fails that
 * purchase with the code; the failover moves to the next partner.
 */
public final class PartnerAgentCredential implements AgentCredentials {
    private record Issued(Token token, PaymentHub.CardOnFile card, String credentialRef) {}

    private final String agentUrl, merchantName, merchantId;
    private final AgentCredentials fallback;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Map<String, Issued> issued = new ConcurrentHashMap<>();
    private final Map<String, Boolean> spent = new ConcurrentHashMap<>();

    public PartnerAgentCredential(String agentUrl, String merchantName, String merchantId, AgentCredentials fallback) {
        this.agentUrl = agentUrl.replaceAll("/+$", "");
        this.merchantName = merchantName;
        this.merchantId = merchantId;
        this.fallback = fallback;
    }

    @Override
    public Token issue(Instruction in, long nowMs) {
        String body = String.format("{\"merchant\":\"%s\",\"merchantId\":\"%s\",\"amountMinor\":%d,\"instruction\":\"%s\"}",
                merchantName, merchantId, in.amountMinor(), in.mandateId());
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(agentUrl + "/v1/partners/" + in.partnerId() + "/credentials"))
                    .timeout(Duration.ofSeconds(20)).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            String code = field(r.body(), "code");
            // the partner has no agent here, or its agent no approved autonomous mandate yet: the simulator
            if (r.statusCode() == 404 || (r.statusCode() == 409 && "no_mandate".equals(code))) return fallback.issue(in, nowMs);
            if (r.statusCode() != 200)  // partner controls (daily_cap, agent_total_limit, agent_paused, agent_revoked), the mandate, the network
                throw new Refused(r.statusCode() >= 500 ? Iso8583.ISSUER_UNAVAILABLE : Iso8583.DO_NOT_HONOUR, "partner agent HTTP " + r.statusCode() + " " + Optional.ofNullable(code).orElse("") + ": " + r.body());
            String token = field(r.body(), "token"), cryptogram = field(r.body(), "cryptogram");
            String mm = field(r.body(), "tokenExpirationMonth"), yyyy = field(r.body(), "tokenExpirationYear"), eci = field(r.body(), "eci");
            if (token == null || cryptogram == null || mm == null || yyyy == null) throw new Refused(Iso8583.SYSTEM_MALFUNCTION, "partner agent: incomplete credential");
            // the checkout passes the credential as a card reference the rails worker charges as a network token
            String ref = "nt:" + token + ":" + mm + yyyy.substring(2) + ":" + (eci == null ? "07" : eci) + ":" + cryptogram;
            Token t = new Token(token, cryptogram, in, nowMs + 15 * 60_000L);
            issued.put(token, new Issued(t, new PaymentHub.CardOnFile(token, mm, yyyy, null, ref), field(r.body(), "credentialRef")));
            return t;
        } catch (java.io.IOException e) {
            return fallback.issue(in, nowMs);   // no partner-agent module (profile without it): partners keep their card on file
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted asking the partner agent", e);
        }
    }

    private static String field(String json, String name) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(name) + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        return m.find() ? m.group(1) : null;
    }

    /**
     * Reports the outcome to the partner's agent (and through it the PSP and the network): APPROVED counts the purchase
     * against the partner's standing mandate, DECLINED gives its amount back. Best effort: a lost confirmation leaves the
     * credential ISSUED at the network, which expires it.
     */
    @Override
    public void confirm(String token, boolean approved) {
        Issued i = issued.get(token);
        if (i == null) { fallback.confirm(token, approved); return; }
        if (i.credentialRef() == null) return;
        try {
            http.send(HttpRequest.newBuilder(URI.create(agentUrl + "/v1/partners/" + i.token().instruction().partnerId() + "/credentials/" + i.credentialRef() + "/confirmation"))
                    .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"status\":\"" + (approved ? "APPROVED" : "DECLINED") + "\"}")).build(), HttpResponse.BodyHandlers.discarding());
        } catch (java.io.IOException e) {
            // best effort (see above)
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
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
