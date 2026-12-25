package dev.difme.vc.surface;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import java.util.Set;

/**
 * A human action confirmed on the edge trusted surface (ADR-034 §5): a JWS of {@code typ surface-event+jwt} signed by
 * the human's holder key, which never leaves the device's TEE, plus the device's EAT. The event names the action, the
 * mandate and the digest of what was shown, carries a single-use {@code jti}, and binds the EAT by its digest; the EAT
 * must appraise as affirming. No agent workload holds the holder key, so no agent can produce one (NoAutonomousESign).
 */
public final class SurfaceEvents {
    public static final String TYP = "surface-event+jwt";
    /**
     * approve: one purchase (a closed mandate's digest) under an open mandate that asks for it (passkey step-up).
     * grant, instruct, service and consent belong to open finance (ADR-040): an authorisation request, one held payment,
     * one service request, and a processing consent.
     */
    public static final Set<String> ACTIONS = Set.of("register", "revoke", "pause", "resume", "esign", "approve", "grant", "instruct", "service", "consent");
    /** What another service may have confirmed here; the mandate actions stay with the mandates. */
    public static final Set<String> CONFIRMABLE = Set.of("grant", "instruct", "service", "consent");
    private final EatAppraiser eat;
    private final long maxAgeSeconds;

    public SurfaceEvents(EatAppraiser eat, long maxAgeSeconds) {
        this.eat = eat;
        this.maxAgeSeconds = maxAgeSeconds;
    }

    /** A verified event: the jti is consumed by the caller in the same transaction as the action. */
    public record Event(String jti, String action, String mandateId, String digest, String deviceId) {}

    public static final class Refused extends RuntimeException {
        public Refused(String m) { super(m); }
    }

    /**
     * Verifies an event for {@code action} on {@code mandateId}, signed by {@code holderJwk}; {@code digest}, when not
     * null, must match the event's digest (what the human saw).
     */
    public Event verify(String eventJws, String deviceEat, JsonNode holderJwk, String action, String mandateId, String digest, long now) {
        if (eventJws == null || deviceEat == null) throw new Refused("trusted-surface event and device EAT required");
        Jws.Parsed j;
        try {
            j = Jws.verify(eventJws, Jwk.toKey(holderJwk));
        } catch (IllegalArgumentException e) {
            throw new Refused("trusted-surface event: " + e.getMessage());
        }
        if (!TYP.equals(j.header().path("typ").asText())) throw new Refused("trusted-surface event: typ");
        ObjectNode p = j.payload();
        String jti = p.path("jti").asText("");
        if (!jti.matches("[A-Za-z0-9_-]{16,64}")) throw new Refused("trusted-surface event: jti");
        if (!action.equals(p.path("action").asText())) throw new Refused("trusted-surface event: not a " + action + " event");
        if (!mandateId.equals(p.path("mandate_id").asText())) throw new Refused("trusted-surface event: other mandate");
        if (digest != null && !digest.equals(p.path("digest").asText())) throw new Refused("trusted-surface event: digest differs from what was signed");
        long iat = p.path("iat").asLong(-1);
        if (iat < 0 || iat > now + 30 || iat < now - maxAgeSeconds) throw new Refused("trusted-surface event: stale");
        byte[] eatBytes;
        byte[] nonce;
        try {
            eatBytes = B64.dec(deviceEat);
            nonce = B64.dec(p.path("eat_nonce").asText(""));
        } catch (IllegalArgumentException e) {
            throw new Refused("device EAT: not base64url");
        }
        if (!B64.enc(B64.sha256(eatBytes)).equals(p.path("eat_digest").asText())) throw new Refused("device EAT: not the one the event names");
        String device = p.path("device_id").asText("");
        if (device.isEmpty() || nonce.length == 0) throw new Refused("trusted-surface event: device_id and eat_nonce required");
        EatAppraiser.Appraisal a = eat.appraise(device, eatBytes, nonce, p.path("binary_sha256").asText(""));
        if (!a.affirming()) throw new Refused("device EAT not affirming: " + String.join(",", a.failed()));
        return new Event(jti, action, mandateId, p.path("digest").asText(null), device);
    }
}
