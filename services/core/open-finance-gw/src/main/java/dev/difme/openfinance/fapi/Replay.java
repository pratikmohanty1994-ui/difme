package dev.difme.openfinance.fapi;

/** Spends a one-time identifier: false when it was spent before. */
@FunctionalInterface
public interface Replay {
    boolean first(String kind, String id, long expiresAt);
}
