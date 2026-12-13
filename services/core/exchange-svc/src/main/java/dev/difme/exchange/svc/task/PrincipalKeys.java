package dev.difme.exchange.svc.task;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.spec.ECFieldFp;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.util.Base64;

/**
 * A principal's device key as a public JWK: EC P-256 only (the key store of the bank app's core signs ES256). The
 * point is checked to lie on the curve before it is accepted, and the key is named by its RFC 7638 thumbprint.
 */
final class PrincipalKeys {
    private static final ECParameterSpec P256;

    static {
        try {
            AlgorithmParameters a = AlgorithmParameters.getInstance("EC");
            a.init(new ECGenParameterSpec("secp256r1"));
            P256 = a.getParameterSpec(ECParameterSpec.class);
        } catch (GeneralSecurityException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private PrincipalKeys() {}

    /** RFC 7638: SHA-256 over the required members in lexicographic order, base64url without padding. */
    static String thumbprint(JsonNode jwk) {
        String x = coordinate(jwk, "x"), y = coordinate(jwk, "y");
        String canonical = "{\"crv\":\"P-256\",\"kty\":\"EC\",\"x\":\"" + x + "\",\"y\":\"" + y + "\"}";
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(d);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The key, refused (400) unless it is a P-256 public key whose point is on the curve. */
    static PublicKey publicKey(JsonNode jwk) {
        BigInteger x = new BigInteger(1, Base64.getUrlDecoder().decode(coordinate(jwk, "x")));
        BigInteger y = new BigInteger(1, Base64.getUrlDecoder().decode(coordinate(jwk, "y")));
        BigInteger p = ((ECFieldFp) P256.getCurve().getField()).getP();
        BigInteger a = P256.getCurve().getA(), b = P256.getCurve().getB();
        boolean onCurve = x.compareTo(p) < 0 && y.compareTo(p) < 0
                && y.modPow(BigInteger.TWO, p).equals(x.modPow(BigInteger.valueOf(3), p).add(a.multiply(x)).add(b).mod(p));
        if (!onCurve) throw new TaskMarket.Refused(400, "jwk: the point is not on P-256");
        try {
            return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(new ECPoint(x, y), P256));
        } catch (GeneralSecurityException e) {
            throw new TaskMarket.Refused(400, "jwk: not a P-256 public key");
        }
    }

    /** A coordinate of a public P-256 JWK: 32 bytes in base64url; a private member ({@code d}) is refused. */
    private static String coordinate(JsonNode jwk, String name) {
        if (jwk == null || !jwk.isObject() || !"EC".equals(jwk.path("kty").asText()) || !"P-256".equals(jwk.path("crv").asText()))
            throw new TaskMarket.Refused(400, "jwk: an EC P-256 public key is required");
        if (jwk.has("d")) throw new TaskMarket.Refused(400, "jwk: a private key must never be sent");
        String v = jwk.path(name).asText("");
        if (!v.matches("[A-Za-z0-9_-]{43}")) throw new TaskMarket.Refused(400, "jwk." + name + ": 32 bytes in base64url");
        return v;
    }
}
