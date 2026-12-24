package dev.difme.vc.jose;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.Arrays;

/** Public JWKs (RFC 7517) for EC P-256 and RSA, and their RFC 7638 thumbprints. A JWK carrying "d" is refused. */
public final class Jwk {
    public static final ObjectMapper JSON = new ObjectMapper();

    private Jwk() {}

    public static PublicKey toKey(JsonNode jwk) {
        if (jwk == null || !jwk.isObject()) throw new IllegalArgumentException("jwk: object required");
        if (jwk.has("d") || jwk.has("p") || jwk.has("q")) throw new IllegalArgumentException("jwk: private key material refused");
        try {
            switch (jwk.path("kty").asText()) {
                case "EC" -> {
                    if (!"P-256".equals(jwk.path("crv").asText())) throw new IllegalArgumentException("jwk: only EC P-256");
                    AlgorithmParameters p = AlgorithmParameters.getInstance("EC");
                    p.init(new ECGenParameterSpec("secp256r1"));
                    ECParameterSpec spec = p.getParameterSpec(ECParameterSpec.class);
                    ECPoint w = new ECPoint(uint(jwk, "x", 32), uint(jwk, "y", 32));
                    return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(w, spec));
                }
                case "RSA" -> {
                    BigInteger n = uint(jwk, "n", 0);
                    if (n.bitLength() < 2048) throw new IllegalArgumentException("jwk: RSA keys of at least 2048 bits");
                    return KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(n, uint(jwk, "e", 0)));
                }
                default -> throw new IllegalArgumentException("jwk: kty must be EC or RSA");
            }
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("jwk: " + e.getMessage(), e);
        }
    }

    private static BigInteger uint(JsonNode jwk, String f, int len) {
        String v = jwk.path(f).asText("");
        if (v.isEmpty()) throw new IllegalArgumentException("jwk: " + f + " missing");
        byte[] b = B64.dec(v);
        if (len > 0 && b.length != len) throw new IllegalArgumentException("jwk: " + f + " must be " + len + " bytes");
        return new BigInteger(1, b);
    }

    public static ObjectNode fromKey(PublicKey k) {
        ObjectNode o = JSON.createObjectNode();
        if (k instanceof ECPublicKey ec) {
            o.put("kty", "EC").put("crv", "P-256").put("x", B64.enc(fixed(ec.getW().getAffineX(), 32))).put("y", B64.enc(fixed(ec.getW().getAffineY(), 32)));
        } else if (k instanceof RSAPublicKey r) {
            o.put("kty", "RSA").put("n", B64.enc(unsigned(r.getModulus()))).put("e", B64.enc(unsigned(r.getPublicExponent())));
        } else {
            throw new IllegalArgumentException("jwk: unsupported key " + k.getAlgorithm());
        }
        return o;
    }

    /** RFC 7638: SHA-256 over the required members in lexicographic order, base64url. */
    public static String thumbprint(JsonNode jwk) {
        String json = switch (jwk.path("kty").asText()) {
            case "EC" -> "{\"crv\":\"" + jwk.path("crv").asText() + "\",\"kty\":\"EC\",\"x\":\"" + jwk.path("x").asText() + "\",\"y\":\"" + jwk.path("y").asText() + "\"}";
            case "RSA" -> "{\"e\":\"" + jwk.path("e").asText() + "\",\"kty\":\"RSA\",\"n\":\"" + jwk.path("n").asText() + "\"}";
            default -> throw new IllegalArgumentException("jwk: kty must be EC or RSA");
        };
        return B64.enc(B64.sha256(json.getBytes(StandardCharsets.UTF_8)));
    }

    static byte[] fixed(BigInteger v, int len) {
        byte[] b = unsigned(v);
        if (b.length == len) return b;
        byte[] out = new byte[len];
        System.arraycopy(b, 0, out, len - b.length, b.length);
        return out;
    }

    static byte[] unsigned(BigInteger v) {
        byte[] b = v.toByteArray();
        return b.length > 1 && b[0] == 0 ? Arrays.copyOfRange(b, 1, b.length) : b;
    }
}
