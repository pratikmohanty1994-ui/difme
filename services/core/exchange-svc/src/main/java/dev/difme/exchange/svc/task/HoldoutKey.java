package dev.difme.exchange.svc.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.KeyFactory;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * The verifier node's holdout key (ADR-037 Tier 2), published for buyers: a buyer seals its hidden tests with a fresh
 * AES-256-GCM key and wraps that key to this RSA key (RSA-OAEP-256), and only the node's security module, where the
 * private half was made and stays, can unwrap it. The exchange only relays the public key; it never sees a holdout.
 *
 * <p>The key is read from the module ({@code GET /v1/certs/<label>}; for an encryption key the slot holds the X.509
 * SubjectPublicKeyInfo), refused unless it is RSA of at least 2048 bits, and kept for {@link #TTL_MS}.
 */
public final class HoldoutKey {
    static final long TTL_MS = 300_000;
    private static final int MIN_BITS = 2048;
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Where the public key comes from: base64 SubjectPublicKeyInfo DER. */
    public interface Source {
        String spki(String label) throws Exception;
    }

    /** What buyers get: the key as SubjectPublicKeyInfo and as a JWK (RFC 7517), for whichever their tooling takes. */
    public record Published(String kid, String alg, String spki, Map<String, String> jwk) {}

    public static Source securityModule(String base) {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
        return label -> {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base + "/v1/certs/" + label)).timeout(Duration.ofSeconds(5))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) throw new IllegalStateException("GET /v1/certs/" + label + ": HTTP " + r.statusCode());
            JsonNode k = JSON.readTree(r.body()).path("x5c");
            if (!k.isTextual()) throw new IllegalStateException("GET /v1/certs/" + label + ": no key");
            return k.asText();
        };
    }

    private final Source source;
    private final String label;
    private final LongSupplier clockMs;
    private volatile Published cached;
    private volatile long fetchedAtMs;

    public HoldoutKey(Source source, String label, LongSupplier clockMs) {
        this.source = source;
        this.label = label;
        this.clockMs = clockMs;
    }

    /** The key, from the module at most every {@link #TTL_MS}; a 503 when the module cannot be read. */
    public Published get() {
        Published p = cached;
        long now = clockMs.getAsLong();
        if (p != null && now - fetchedAtMs < TTL_MS) return p;
        String spki;
        try {
            spki = source.spki(label).replaceAll("\\s", "");
        } catch (Exception e) {
            throw new TaskMarket.Refused(503, "the verifier's holdout key is not available: " + e.getMessage());
        }
        p = publish(label, spki);
        cached = p;
        fetchedAtMs = now;
        return p;
    }

    static Published publish(String kid, String spki) {
        RSAPublicKey k;
        try {
            if (!(KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(spki))) instanceof RSAPublicKey rsa))
                throw new IllegalStateException("not an RSA key");
            k = rsa;
        } catch (Exception e) {
            throw new TaskMarket.Refused(503, "the verifier's holdout key is not an RSA public key: " + e.getMessage());
        }
        if (k.getModulus().bitLength() < MIN_BITS)
            throw new TaskMarket.Refused(503, "the verifier's holdout key has " + k.getModulus().bitLength() + " bits, under " + MIN_BITS);
        Map<String, String> jwk = new LinkedHashMap<>();
        jwk.put("kty", "RSA");
        jwk.put("kid", kid);
        jwk.put("use", "enc");
        jwk.put("alg", "RSA-OAEP-256");
        jwk.put("n", unsigned(k.getModulus()));
        jwk.put("e", unsigned(k.getPublicExponent()));
        return new Published(kid, "RSA-OAEP-256", spki, java.util.Collections.unmodifiableMap(jwk));
    }

    /** base64url of the big-endian magnitude, without the sign byte (RFC 7518 §6.3.1). */
    private static String unsigned(BigInteger v) {
        byte[] b = v.toByteArray();
        if (b.length > 1 && b[0] == 0) b = Arrays.copyOfRange(b, 1, b.length);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }
}
