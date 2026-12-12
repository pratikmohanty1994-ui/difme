package dev.difme.offermate.jose;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Iterator;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * The JOSE pieces the shopping agent needs, the same as vc-mandate-svc's (dev.difme.vc.jose), so the digests and
 * signatures it makes are the ones the mandate service checks: base64url, SHA-256, RFC 8785 JCS, EC P-256 JWKs with
 * their RFC 7638 thumbprints, and compact ES256 JWS (RFC 7515/7518) signed by the security module.
 */
public final class Jose {
    public static final ObjectMapper JSON = new ObjectMapper();
    public static final String THUMB_URI = "urn:ietf:params:oauth:jwk-thumbprint:sha-256:";

    private Jose() {}

    public static String b64(byte[] b) { return Base64.getUrlEncoder().withoutPadding().encodeToString(b); }

    public static byte[] unb64(String s) { return Base64.getUrlDecoder().decode(s); }

    public static byte[] sha256(byte[] b) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(b);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** base64url(SHA-256(JCS(n))): the digest an open mandate is bound by and a trusted-surface event confirms. */
    public static String digest(JsonNode n) {
        return b64(sha256(canonicalize(n).getBytes(StandardCharsets.UTF_8)));
    }

    // ---- JWS ---------------------------------------------------------------------------------------------------

    /** A compact ES256 JWS of {@code payload}; {@code sign} turns the signing input into the 64-byte r‖s signature. */
    public static String signEs256(ObjectNode header, JsonNode payload, UnaryOperator<byte[]> sign) {
        header.put("alg", "ES256");
        String input = b64(header.toString().getBytes(StandardCharsets.UTF_8)) + "." + b64(payload.toString().getBytes(StandardCharsets.UTF_8));
        byte[] sig = sign.apply(input.getBytes(StandardCharsets.US_ASCII));
        if (sig.length != 64) throw new IllegalStateException("ES256: a 64-byte signature expected, got " + sig.length);
        return input + "." + b64(sig);
    }

    /** The payload of a compact JWS, without checking the signature (the mandate service checks it). */
    public static ObjectNode payload(String jws) {
        String[] p = jws == null ? new String[0] : jws.split("\\.", -1);
        if (p.length != 3) throw new IllegalArgumentException("not a compact JWS");
        try {
            JsonNode n = JSON.readTree(unb64(p[1]));
            if (n instanceof ObjectNode o) return o;
        } catch (java.io.IOException | IllegalArgumentException e) {
            throw new IllegalArgumentException("not a compact JWS");
        }
        throw new IllegalArgumentException("not a compact JWS");
    }

    // ---- JWK ---------------------------------------------------------------------------------------------------

    /** The public JWK of an EC P-256 key. */
    public static ObjectNode jwk(PublicKey k) {
        if (!(k instanceof ECPublicKey ec) || ec.getParams().getCurve().getField().getFieldSize() != 256)
            throw new IllegalArgumentException("jwk: an EC P-256 key expected");
        return JSON.createObjectNode().put("kty", "EC").put("crv", "P-256")
                .put("x", b64(fixed(ec.getW().getAffineX()))).put("y", b64(fixed(ec.getW().getAffineY())));
    }

    /** The key of a public EC P-256 JWK; refused when it is anything else or carries a private member. */
    public static PublicKey key(JsonNode jwk) {
        if (jwk == null || !jwk.isObject() || !"EC".equals(jwk.path("kty").asText()) || !"P-256".equals(jwk.path("crv").asText()))
            throw new IllegalArgumentException("jwk: an EC P-256 public key");
        if (jwk.has("d")) throw new IllegalArgumentException("jwk: a private key must never leave the device");
        try {
            byte[] x = unb64(jwk.path("x").asText()), y = unb64(jwk.path("y").asText());
            if (x.length != 32 || y.length != 32) throw new IllegalArgumentException("jwk: x and y are 32 bytes");
            AlgorithmParameters ap = AlgorithmParameters.getInstance("EC");
            ap.init(new ECGenParameterSpec("secp256r1"));
            ECParameterSpec spec = ap.getParameterSpec(ECParameterSpec.class);
            // the point must be on the curve (KeyFactory checks it), so a crafted key cannot be registered
            return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(new ECPoint(new BigInteger(1, x), new BigInteger(1, y)), spec));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalArgumentException(e.getMessage() != null && e.getMessage().startsWith("jwk:") ? e.getMessage() : "jwk: not a P-256 point");
        }
    }

    /** RFC 7638 thumbprint of an EC JWK (crv, kty, x, y in that order), base64url. */
    public static String thumbprint(JsonNode jwk) {
        String json = "{\"crv\":\"" + jwk.path("crv").asText() + "\",\"kty\":\"EC\",\"x\":\"" + jwk.path("x").asText() + "\",\"y\":\""
                + jwk.path("y").asText() + "\"}";
        return b64(sha256(json.getBytes(StandardCharsets.UTF_8)));
    }

    private static byte[] fixed(BigInteger v) {
        byte[] b = v.toByteArray();
        if (b.length > 1 && b[0] == 0) b = Arrays.copyOfRange(b, 1, b.length);
        if (b.length == 32) return b;
        byte[] out = new byte[32];
        System.arraycopy(b, 0, out, 32 - b.length, b.length);
        return out;
    }

    // ---- JCS (RFC 8785), as dev.difme.vc.jose.Jcs -------------------------------------------------------------------

    public static String canonicalize(JsonNode n) {
        StringBuilder b = new StringBuilder();
        write(n, b);
        return b.toString();
    }

    private static void write(JsonNode n, StringBuilder b) {
        if (n == null || n.isNull() || n.isMissingNode()) { b.append("null"); return; }
        if (n.isBoolean()) { b.append(n.booleanValue()); return; }
        if (n.isNumber()) { b.append(number(n.doubleValue())); return; }
        if (n.isTextual()) { string(n.textValue(), b); return; }
        if (n.isArray()) {
            b.append('[');
            for (int i = 0; i < n.size(); i++) { if (i > 0) b.append(','); write(n.get(i), b); }
            b.append(']');
            return;
        }
        List<String> names = new ArrayList<>();
        for (Iterator<String> it = n.fieldNames(); it.hasNext(); ) names.add(it.next());
        names.sort(String::compareTo);                            // UTF-16 code units (RFC 8785 §3.2.3)
        b.append('{');
        for (int i = 0; i < names.size(); i++) {
            if (i > 0) b.append(',');
            string(names.get(i), b);
            b.append(':');
            write(n.get(names.get(i)), b);
        }
        b.append('}');
    }

    private static void string(String s, StringBuilder b) {
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\b' -> b.append("\\b");
                case '\f' -> b.append("\\f");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
                }
            }
        }
        b.append('"');
    }

    /** ECMAScript Number::toString for a finite double (RFC 8785 §3.2.2.3). */
    static String number(double d) {
        if (Double.isNaN(d) || Double.isInfinite(d)) throw new IllegalArgumentException("JCS: NaN and Infinity are not JSON");
        if (d == 0) return "0";
        String sign = d < 0 ? "-" : "";
        double a = Math.abs(d);
        BigDecimal exact = new BigDecimal(a), bd = null;
        for (int p = 1; p <= 17 && bd == null; p++) {
            BigDecimal c = exact.round(new MathContext(p, RoundingMode.HALF_EVEN));
            if (c.doubleValue() == a) bd = c.stripTrailingZeros();
        }
        String digits = bd.unscaledValue().toString();
        int k = digits.length();
        int n = k - bd.scale();
        StringBuilder r = new StringBuilder(sign);
        if (k <= n && n <= 21) {
            r.append(digits).append("0".repeat(n - k));
        } else if (0 < n && n <= 21) {
            r.append(digits, 0, n).append('.').append(digits, n, k);
        } else if (-6 < n && n <= 0) {
            r.append("0.").append("0".repeat(-n)).append(digits);
        } else {
            int e = n - 1;
            r.append(digits.charAt(0));
            if (k > 1) r.append('.').append(digits, 1, k);
            r.append('e').append(e >= 0 ? "+" : "-").append(Math.abs(e));
        }
        return r.toString();
    }
}
