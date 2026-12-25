package dev.difme.vc.hsm;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keyed operations the OVSE needs from the security module, the keys never leaving it: HMAC-SHA256 for salted subject
 * digests ({@code /v1/hmac}, key {@code ovse-subject}) and AES-GCM for the claims kept under a consent
 * ({@code /v1/data/encrypt|decrypt}, key {@code ovse-claims}).
 */
public class HsmData {
    private static final Pattern FIELD = Pattern.compile("\"(mac|ciphertext|data)\"\\s*:\\s*\"([0-9A-Fa-f]*)\"");
    private final String base;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    public HsmData(String base) {
        this.base = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    public byte[] hmac(String key, byte[] data) { return call("/v1/hmac", key, "data", data, null, "mac"); }

    public byte[] encrypt(String key, byte[] data, byte[] aad) { return call("/v1/data/encrypt", key, "data", data, aad, "ciphertext"); }

    public byte[] decrypt(String key, byte[] ciphertext, byte[] aad) { return call("/v1/data/decrypt", key, "ciphertext", ciphertext, aad, "data"); }

    /** RSA-OAEP-256 with a key made for decryption: the content key of a JWE encrypted to it. IllegalArgumentException when it is not. */
    public byte[] unwrap(String key, byte[] wrapped) { return call("/v1/rsa/decrypt", key, "data", wrapped, null, "data"); }

    private byte[] call(String path, String key, String field, byte[] value, byte[] aad, String out) {
        HexFormat hex = HexFormat.of();
        String body = "{\"key\":\"" + key + "\",\"" + field + "\":\"" + hex.formatHex(value) + "\""
                + (aad == null ? "" : ",\"aad\":\"" + hex.formatHex(aad) + "\"") + "}";
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() == 422) throw new IllegalArgumentException("not encrypted to " + key);
            if (r.statusCode() != 200) throw new IllegalStateException("security module " + r.statusCode() + " for " + key);
            Matcher m = FIELD.matcher(r.body());
            while (m.find()) if (m.group(1).equals(out)) return hex.parseHex(m.group(2));
            throw new IllegalStateException("security module: no " + out);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("security module unreachable: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }
}
