package dev.difme.vc.jose;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.MGF1ParameterSpec;
import java.util.Arrays;
import java.util.function.UnaryOperator;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;

/**
 * Compact JWE (RFC 7516) with RSA-OAEP-256 and A256GCM, and nothing else. The recipient's private key stays in the
 * security module: {@link #open} is given the module's unwrap operation, not a key.
 */
public final class Jwe {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int IV = 12, TAG = 16;

    private Jwe() {}

    public static String seal(byte[] plain, PublicKey to, String kid) {
        if (!(to instanceof RSAPublicKey)) throw new IllegalArgumentException("jwe: an RSA key is needed");
        ObjectNode h = Jwk.JSON.createObjectNode().put("alg", "RSA-OAEP-256").put("enc", "A256GCM").put("kid", kid);
        String header = B64.enc(h.toString());
        byte[] cek = new byte[32], iv = new byte[IV];
        RANDOM.nextBytes(cek);
        RANDOM.nextBytes(iv);
        try {
            Cipher rsa = Cipher.getInstance("RSA/ECB/OAEPPadding");
            rsa.init(Cipher.ENCRYPT_MODE, to, new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT));
            byte[] wrapped = rsa.doFinal(cek);
            byte[] out = aes(Cipher.ENCRYPT_MODE, cek, iv, header).doFinal(plain);
            int cut = out.length - TAG;
            return header + "." + B64.enc(wrapped) + "." + B64.enc(iv) + "." + B64.enc(Arrays.copyOf(out, cut)) + "." + B64.enc(Arrays.copyOfRange(out, cut, out.length));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("jwe: " + e.getMessage(), e);
        } finally {
            Arrays.fill(cek, (byte) 0);
        }
    }

    /** The plaintext, when {@code compact} is encrypted to {@code kid}; IllegalArgumentException for anything malformed or altered. */
    public static byte[] open(String compact, String kid, UnaryOperator<byte[]> unwrap) {
        String[] p = compact == null ? new String[0] : compact.split("\\.", -1);
        if (p.length != 5) throw new IllegalArgumentException("jwe: five parts expected");
        byte[] cek = null;
        try {
            var h = Jwk.JSON.readTree(B64.dec(p[0]));
            if (!"RSA-OAEP-256".equals(h.path("alg").asText()) || !"A256GCM".equals(h.path("enc").asText()) || h.has("zip") || h.has("crit"))
                throw new IllegalArgumentException("jwe: RSA-OAEP-256 with A256GCM only");
            if (!kid.equals(h.path("kid").asText())) throw new IllegalArgumentException("jwe: encrypted to another key");
            byte[] iv = B64.dec(p[2]), text = B64.dec(p[3]), tag = B64.dec(p[4]);
            if (iv.length != IV || tag.length != TAG) throw new IllegalArgumentException("jwe: iv or tag length");
            cek = unwrap.apply(B64.dec(p[1]));
            if (cek.length != 32) throw new IllegalArgumentException("jwe: content key length");
            byte[] in = Arrays.copyOf(text, text.length + TAG);
            System.arraycopy(tag, 0, in, text.length, TAG);
            return aes(Cipher.DECRYPT_MODE, cek, iv, p[0]).doFinal(in);
        } catch (java.io.IOException | GeneralSecurityException e) {
            throw new IllegalArgumentException("jwe: does not open", e);
        } finally {
            if (cek != null) Arrays.fill(cek, (byte) 0);
        }
    }

    private static Cipher aes(int mode, byte[] cek, byte[] iv, String header) throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(mode, new SecretKeySpec(cek, "AES"), new GCMParameterSpec(TAG * 8, iv));
        c.updateAAD(header.getBytes(StandardCharsets.US_ASCII));
        return c;
    }
}
