package dev.difme.exchange.svc.fix;

import jakarta.enterprise.context.ApplicationScoped;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Buying partners' FIX logon credentials (ADR-032): issued once per partner by OME's operator API, answered once, and
 * kept only as a salted SHA-256 hash; issuing again replaces the old one. In memory: a restart means reissuing
 * (open item: keep the hashes in the exchange's state store).
 */
@ApplicationScoped
public class FixCredentials {
    private record Stored(byte[] salt, byte[] hash) {}

    private static final SecureRandom RANDOM = new SecureRandom();
    private final Map<String, Stored> byPartner = new ConcurrentHashMap<>();

    /** A new password for the partner (its SenderCompID); the old one stops working. */
    public String issue(String partnerRef) {
        byte[] raw = new byte[24];
        RANDOM.nextBytes(raw);
        String password = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        byPartner.put(partnerRef, new Stored(salt, hash(salt, password)));
        return password;
    }

    public boolean check(String partnerRef, String password) {
        Stored s = partnerRef == null ? null : byPartner.get(partnerRef);
        if (s == null || password == null) return false;
        return MessageDigest.isEqual(s.hash(), hash(s.salt(), password));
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
