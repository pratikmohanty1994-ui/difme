package dev.difme.offermate.ports;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * RFC 9421 HTTP Message Signatures in the Web Bot Auth profile DIFME's stores check (services/scheme-sim
 * internal/webbotauth): Ed25519, the key named by its RFC 7638 thumbprint in the card network's agent registry, a
 * window of 60 s and a nonce, covering {@code @method}, {@code @authority}, {@code @path}, {@code @query} and, for a
 * body, {@code content-digest} (RFC 9530, sha-256). The private key never leaves the security module: {@code sign}
 * is its Ed25519 operation.
 */
public final class WebBotAuth {
    public static final String TAG = "agent-payer-auth";
    public static final long WINDOW_S = 60;

    private WebBotAuth() {}

    /** The key's RFC 7638 thumbprint (its keyid): base64url SHA-256 of {@code {"crv":"Ed25519","kty":"OKP","x":…}}. */
    public static String thumbprint(byte[] rawPublicKey) {
        if (rawPublicKey.length != 32) throw new IllegalArgumentException("an Ed25519 public key is 32 bytes");
        String jwk = "{\"crv\":\"Ed25519\",\"kty\":\"OKP\",\"x\":\"" + Base64.getUrlEncoder().withoutPadding().encodeToString(rawPublicKey) + "\"}";
        return Base64.getUrlEncoder().withoutPadding().encodeToString(sha256(jwk.getBytes(StandardCharsets.UTF_8)));
    }

    public static String contentDigest(byte[] body) {
        return "sha-256=:" + Base64.getEncoder().encodeToString(sha256(body)) + ":";
    }

    /**
     * The headers that sign this request: Content-Digest (with a body), Signature-Input and Signature. {@code nonce}
     * is used once; {@code nowS} is the creation time in seconds.
     */
    public static Map<String, String> headers(String method, URI uri, byte[] body, byte[] rawPublicKey, UnaryOperator<byte[]> sign, long nowS, String nonce) {
        if (!nonce.matches("[A-Za-z0-9_-]{8,64}")) throw new IllegalArgumentException("nonce");
        Map<String, String> components = new LinkedHashMap<>();
        components.put("@method", method.toUpperCase(Locale.ROOT));
        components.put("@authority", uri.getRawAuthority().toLowerCase(Locale.ROOT));
        components.put("@path", uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath());
        components.put("@query", "?" + (uri.getRawQuery() == null ? "" : uri.getRawQuery()));
        Map<String, String> out = new LinkedHashMap<>();
        if (body != null && body.length > 0) {
            String d = contentDigest(body);
            components.put("content-digest", d);
            out.put("Content-Digest", d);
        }
        String list = "(\"" + String.join("\" \"", components.keySet()) + "\")";
        String params = ";created=" + nowS + ";expires=" + (nowS + WINDOW_S) + ";keyid=\"" + thumbprint(rawPublicKey) + "\";alg=\"ed25519\";nonce=\""
                + nonce + "\";tag=\"" + TAG + "\"";
        StringBuilder base = new StringBuilder();
        components.forEach((k, v) -> base.append('"').append(k).append("\": ").append(v).append('\n'));
        base.append("\"@signature-params\": ").append(list).append(params);
        byte[] signature = sign.apply(base.toString().getBytes(StandardCharsets.UTF_8));
        if (signature == null || signature.length != 64) throw new Ports.Unavailable("security module: not an Ed25519 signature");
        out.put("Signature-Input", "sig1=" + list + params);
        out.put("Signature", "sig1=:" + Base64.getEncoder().encodeToString(signature) + ":");
        return out;
    }

    private static byte[] sha256(byte[] b) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(b);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
