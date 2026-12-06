package dev.difme.vc.hsm;

import dev.difme.vc.jose.Signer;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.PublicKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The platform's issuer signature, made inside the security module (emulated TEE): PS256 through {@code /v1/sign/ps256}
 * with the key label {@code vc-issuer}. This service never sees the private key; it only reads the public certificate
 * from {@code /v1/certs/<label>} to publish the issuer's JWKS and to verify its own tokens.
 */
public final class HsmSigner implements Signer {
    private static final Pattern FIELD = Pattern.compile("\"(signature|x5c)\"\\s*:\\s*\"([^\"]*)\"");
    private final String base, label;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private volatile PublicKey publicKey;

    public HsmSigner(String base, String label) {
        this.base = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        this.label = label;
        if (!label.matches("[a-z0-9-]+")) throw new IllegalArgumentException("key label");
    }

    @Override public String alg() { return "PS256"; }
    @Override public String kid() { return label; }

    @Override
    public byte[] sign(byte[] input) {
        String body = "{\"key\":\"" + label + "\",\"data\":\"" + HexFormat.of().formatHex(input) + "\"}";
        String r = call(HttpRequest.newBuilder(URI.create(base + "/v1/sign/ps256")).POST(HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json"), "signature");
        return HexFormat.of().parseHex(r);
    }

    /** The issuer's public key, from its certificate in the security module (cached). */
    public PublicKey publicKey() {
        PublicKey k = publicKey;
        if (k != null) return k;
        String x5c = call(HttpRequest.newBuilder(URI.create(base + "/v1/certs/" + label)).GET(), "x5c");
        try {
            X509Certificate c = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(Base64.getMimeDecoder().decode(x5c)));
            publicKey = k = c.getPublicKey();
            return k;
        } catch (java.security.cert.CertificateException | IllegalArgumentException e) {
            throw new IllegalStateException("security module: unreadable certificate for " + label, e);
        }
    }

    private String call(HttpRequest.Builder b, String field) {
        try {
            HttpResponse<String> r = http.send(b.timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) throw new IllegalStateException("security module " + r.statusCode() + " for " + label);
            Matcher m = FIELD.matcher(r.body());
            while (m.find()) if (m.group(1).equals(field)) return m.group(2);
            throw new IllegalStateException("security module: no " + field);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("security module unreachable: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }
}
