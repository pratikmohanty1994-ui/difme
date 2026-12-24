package dev.difme.offermate.agent;

import java.security.SecureRandom;
import java.util.HexFormat;

/** UUIDv7 (RFC 9562): time-ordered ids, the form DIFME's contracts ask for (mandates, intents). */
public final class Ids {
    private static final SecureRandom RANDOM = new SecureRandom();

    private Ids() {}

    public static String uuid7(long nowMs) {
        byte[] b = new byte[16];
        RANDOM.nextBytes(b);
        for (int i = 0; i < 6; i++) b[i] = (byte) (nowMs >>> (40 - 8 * i));
        b[6] = (byte) (0x70 | (b[6] & 0x0f));
        b[8] = (byte) (0x80 | (b[8] & 0x3f));
        String h = HexFormat.of().formatHex(b);
        return h.substring(0, 8) + "-" + h.substring(8, 12) + "-" + h.substring(12, 16) + "-" + h.substring(16, 20) + "-" + h.substring(20);
    }

    /** A random base64url token of {@code bytes} bytes (nonces). */
    public static String token(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    /** {@code bytes} random bytes in lowercase hex. */
    public static String hex(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return HexFormat.of().formatHex(b);
    }

    public static int below(int bound) {
        return RANDOM.nextInt(bound);
    }

    public static final String UUID7 = "^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$";
}
