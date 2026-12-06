package dev.difme.vc.surface;

/** Appraises a device EAT (RATS, ADR-034 §5): affirming only for a known device, a fresh single-use nonce and an approved binary. */
public interface EatAppraiser {
    record Appraisal(boolean affirming, java.util.List<String> failed) {}

    Appraisal appraise(String deviceId, byte[] eat, byte[] nonce, String binarySha256);
}
