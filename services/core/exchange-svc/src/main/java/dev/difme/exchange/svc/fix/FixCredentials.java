package dev.difme.exchange.svc.fix;

import jakarta.enterprise.context.ApplicationScoped;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

/**
 * Buying partners' FIX logon credentials (ADR-032): issued once per partner by OME's operator API, answered once, and
 * kept only as a salted SHA-256 hash; issuing again replaces the old one. The hashes (never the passwords) are kept
 * in the exchange's state store as kind {@code fix-credential}, so a restart does not force a reissue.
 */
@ApplicationScoped
public class FixCredentials {
    /** What is kept per partner: base64 salt and hash. */
    public record Stored(String partnerRef, String salt, String hash) {}

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder B64 = Base64.getEncoder();
    private static final Base64.Decoder B64D = Base64.getDecoder();
    private final Map<String, Stored> byPartner = new ConcurrentHashMap<>();
    private volatile BiConsumer<String, Stored> sink = (k, v) -> {};

    /** Restores the kept hashes and keeps every later issue (called once the state store is open). */
    public void attach(Iterable<Stored> kept, BiConsumer<String, Stored> sink) {
        for (Stored s : kept) byPartner.put(s.partnerRef(), s);
        this.sink = sink;
    }

    /** A new password for the partner (its SenderCompID); the old one stops working. */
    public String issue(String partnerRef) {
        byte[] raw = new byte[24];
        RANDOM.nextBytes(raw);
        String password = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        Stored s = new Stored(partnerRef, B64.encodeToString(salt), B64.encodeToString(hash(salt, password)));
        byPartner.put(partnerRef, s);
        sink.accept(partnerRef, s);
        return password;
    }

    public boolean check(String partnerRef, String password) {
        Stored s = partnerRef == null ? null : byPartner.get(partnerRef);
        if (s == null || password == null) return false;
        return MessageDigest.isEqual(B64D.decode(s.hash()), hash(B64D.decode(s.salt()), password));
    }

    private static byte[] hash(byte[] salt, String password) {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            d.update(salt);
            return d.digest(password.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
