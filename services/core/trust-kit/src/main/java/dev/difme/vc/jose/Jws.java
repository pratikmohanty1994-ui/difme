package dev.difme.vc.jose;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PSSParameterSpec;

/** Compact JWS (RFC 7515) with ES256 and PS256 (RFC 7518); "none" and every other alg are refused. */
public final class Jws {
    private Jws() {}

    public record Parsed(ObjectNode header, ObjectNode payload, String signingInput, byte[] signature) {}

    public static String sign(ObjectNode header, JsonNode payload, Signer s) {
        header.put("alg", s.alg());
        if (s.kid() != null && !header.has("kid") && !header.has("jwk")) header.put("kid", s.kid());
        String input = B64.enc(header.toString()) + "." + B64.enc(payload.toString());
        return input + "." + B64.enc(s.sign(input.getBytes(StandardCharsets.US_ASCII)));
    }

    public static Parsed parse(String compact) {
        String[] p = compact == null ? new String[0] : compact.split("\\.", -1);
        if (p.length != 3) throw new IllegalArgumentException("jws: three parts expected");
        try {
            ObjectNode h = (ObjectNode) Jwk.JSON.readTree(B64.dec(p[0]));
            ObjectNode b = (ObjectNode) Jwk.JSON.readTree(B64.dec(p[1]));
            return new Parsed(h, b, p[0] + "." + p[1], B64.dec(p[2]));
        } catch (java.io.IOException | ClassCastException | IllegalArgumentException e) {
            throw new IllegalArgumentException("jws: unreadable", e);
        }
    }

    /** Verifies and returns the parsed JWS; throws on a bad signature or an alg that doesn't match the key. */
    public static Parsed verify(String compact, PublicKey key) {
        Parsed j = parse(compact);
        if (!verify(j.header().path("alg").asText(), key, j.signingInput().getBytes(StandardCharsets.US_ASCII), j.signature()))
            throw new IllegalArgumentException("jws: bad signature");
        return j;
    }

    /** Whether {@code signature} (JWS form) over {@code input} is the key's; throws when alg is refused or not the key's. */
    public static boolean verify(String alg, PublicKey key, byte[] input, byte[] signature) {
        try {
            return switch (alg) {
                case "ES256" -> {
                    if (!(key instanceof ECPublicKey)) throw new IllegalArgumentException("jws: ES256 needs an EC key");
                    if (signature.length != 64) yield false;
                    Signature v = Signature.getInstance("SHA256withECDSA");
                    v.initVerify(key);
                    v.update(input);
                    yield v.verify(der(signature));
                }
                case "PS256" -> {
                    if (!(key instanceof RSAPublicKey)) throw new IllegalArgumentException("jws: PS256 needs an RSA key");
                    Signature v = Signature.getInstance("RSASSA-PSS");
                    v.setParameter(new PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1));
                    v.initVerify(key);
                    v.update(input);
                    yield v.verify(signature);
                }
                default -> throw new IllegalArgumentException("jws: alg " + alg + " refused");
            };
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("jws: " + e.getMessage(), e);
        }
    }

    /** R||S (each 32 bytes) to ASN.1 DER, which the JDK's ECDSA verifier takes. */
    static byte[] der(byte[] rs) {
        byte[] r = new BigInteger(1, java.util.Arrays.copyOfRange(rs, 0, 32)).toByteArray();
        byte[] s = new BigInteger(1, java.util.Arrays.copyOfRange(rs, 32, 64)).toByteArray();
        int len = 2 + r.length + 2 + s.length;
        byte[] out = new byte[2 + len];
        int i = 0;
        out[i++] = 0x30; out[i++] = (byte) len;
        out[i++] = 0x02; out[i++] = (byte) r.length; System.arraycopy(r, 0, out, i, r.length); i += r.length;
        out[i++] = 0x02; out[i++] = (byte) s.length; System.arraycopy(s, 0, out, i, s.length);
        return out;
    }

    /** ASN.1 DER ECDSA signature to the 64-byte JWS form (for device and test signers). */
    public static byte[] rs(byte[] der) {
        int i = 2;
        if (der[1] < 0) i += der[1] & 0x7f;                      // long-form length (not for P-256, but be safe)
        int rl = der[i + 1];
        BigInteger r = new BigInteger(1, java.util.Arrays.copyOfRange(der, i + 2, i + 2 + rl));
        i += 2 + rl;
        int sl = der[i + 1];
        BigInteger s = new BigInteger(1, java.util.Arrays.copyOfRange(der, i + 2, i + 2 + sl));
        byte[] out = new byte[64];
        System.arraycopy(Jwk.fixed(r, 32), 0, out, 0, 32);
        System.arraycopy(Jwk.fixed(s, 32), 0, out, 32, 32);
        return out;
    }
}
