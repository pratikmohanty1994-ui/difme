package dev.difme.vc.jose;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

/** base64url without padding (RFC 7515 §2) and SHA-256 helpers. */
public final class B64 {
    private B64() {}

    public static String enc(byte[] b) { return Base64.getUrlEncoder().withoutPadding().encodeToString(b); }

    public static String enc(String s) { return enc(s.getBytes(StandardCharsets.UTF_8)); }

    public static byte[] dec(String s) { return Base64.getUrlDecoder().decode(s); }

    public static String decStr(String s) { return new String(dec(s), StandardCharsets.UTF_8); }

    public static byte[] sha256(byte[] b) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(b);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** base64url(SHA-256(ASCII s)), the digest form SD-JWT uses for disclosures and sd_hash. */
    public static String sha256b64(String s) { return enc(sha256(s.getBytes(StandardCharsets.US_ASCII))); }
}
