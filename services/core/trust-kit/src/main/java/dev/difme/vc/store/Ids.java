package dev.difme.vc.store;

import java.security.SecureRandom;
import java.util.UUID;

/** UUIDv7 (RFC 9562): the id of every record, ordered by time. */
public final class Ids {
    public static final String UUID7 = "[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}";
    private static final SecureRandom RNG = new SecureRandom();

    private Ids() {}

    public static String uuid7() {
        long hi = (System.currentTimeMillis() << 16) | 0x7000L | (RNG.nextInt() & 0x0FFF);
        long lo = (RNG.nextLong() & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L;
        return new UUID(hi, lo).toString();
    }

    /** n random bytes, base64url. */
    public static String secret(int n) {
        byte[] b = new byte[n];
        RNG.nextBytes(b);
        return dev.difme.vc.jose.B64.enc(b);
    }
}
