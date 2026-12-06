package dev.difme.vc.ovse;

import com.fasterxml.jackson.databind.JsonNode;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import dev.difme.vc.uidai.Sandbox;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.PublicKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Trust in issuers reached over HTTP: each trusted issuer with its JWKS URL (configured; UIDAI publishes none, so a real
 * issuer's location is set by the operator). Status answers are fetched from the credential's own status URL, which must
 * be on the issuer's host, and verified with the issuer's key. Keys are cached for {@code ttlSeconds}.
 */
public final class HttpTrust implements IssuerTrust {
    private final Map<String, String> jwksUrls;
    private final java.util.Set<String> simulated;
    private final long ttlMs;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    private record Cached(Map<String, PublicKey> byKid, long until) {}

    public HttpTrust(Map<String, String> jwksUrls, java.util.Set<String> simulatedIssuers, long ttlSeconds) {
        this.jwksUrls = Map.copyOf(jwksUrls);
        this.simulated = java.util.Set.copyOf(simulatedIssuers);
        this.ttlMs = ttlSeconds * 1000;
    }

    @Override
    public boolean knows(String iss) { return jwksUrls.containsKey(iss); }

    @Override
    public PublicKey key(String iss, String kid) {
        Map<String, PublicKey> keys = keys(iss);
        if (keys == null) return null;
        if (kid != null) return keys.get(kid);
        return keys.size() == 1 ? keys.values().iterator().next() : null;
    }

    @Override
    public List<PublicKey> mdocKeys() {
        List<PublicKey> out = new ArrayList<>();
        for (String iss : jwksUrls.keySet()) {
            Map<String, PublicKey> k = keys(iss);
            if (k != null) out.addAll(k.values());
        }
        return out;
    }

    @Override
    public String status(String iss, String statusUrl) {
        if (statusUrl == null || !jwksUrls.containsKey(iss)) throw new IllegalArgumentException("status: unknown issuer");
        URI u = URI.create(statusUrl);
        if (!"https".equals(u.getScheme()) && !"http".equals(u.getScheme())) throw new IllegalArgumentException("status URL scheme");
        String jws = get(statusUrl);
        Jws.Parsed j = Jws.parse(jws);
        PublicKey k = key(iss, j.header().path("kid").asText(null));
        if (k == null) throw new IllegalArgumentException("status answer: unknown key");
        j = Jws.verify(jws, k);
        String id = statusUrl.substring(statusUrl.lastIndexOf('/') + 1);
        if (!Sandbox.STATUS_TYP.equals(j.header().path("typ").asText()) || !iss.equals(j.payload().path("iss").asText())
                || !id.equals(j.payload().path("id").asText())) throw new IllegalArgumentException("status answer does not match");
        return j.payload().path("status").asText();
    }

    @Override
    public boolean simulated(String iss) { return simulated.contains(iss); }

    private Map<String, PublicKey> keys(String iss) {
        String url = jwksUrls.get(iss);
        if (url == null) return null;
        Cached c = cache.get(iss);
        if (c != null && System.currentTimeMillis() < c.until()) return c.byKid();
        Map<String, PublicKey> m = new ConcurrentHashMap<>();
        try {
            for (JsonNode k : Jwk.JSON.readTree(get(url)).path("keys")) m.put(k.path("kid").asText(""), Jwk.toKey(k));
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("issuer keys unreadable");
        }
        cache.put(iss, new Cached(m, System.currentTimeMillis() + ttlMs));
        return m;
    }

    private String get(String url) {
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) throw new IllegalArgumentException("issuer answered " + r.statusCode());
            return r.body().trim();
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("issuer unreachable");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException("interrupted");
        }
    }
}
