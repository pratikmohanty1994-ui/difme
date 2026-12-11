package dev.difme.vc.api;

import dev.difme.vc.surface.EatAppraiser;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Alternative;
import java.util.List;

/** Tests: every device EAT appraises as affirming (the attestation service isn't running). */
@Alternative
@Priority(1)
@ApplicationScoped
public class AffirmingAppraiser implements EatAppraiser {
    @Override
    public Appraisal appraise(String deviceId, byte[] eat, byte[] nonce, String binarySha256) {
        return new Appraisal(true, List.of());
    }

    @Override
    public java.util.Optional<Challenge> challenge(String deviceId) {
        return java.util.Optional.of(new Challenge(("nonce-for-" + deviceId).getBytes(java.nio.charset.StandardCharsets.UTF_8), 1L));
    }
}
