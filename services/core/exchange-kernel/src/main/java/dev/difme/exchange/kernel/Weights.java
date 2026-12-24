package dev.difme.exchange.kernel;

/**
 * Domain weight vector of the universal auction score (PRD FR-17, §5.4.1): price utility, reputation, latency.
 * Each weight is in [0, 1] and they sum to 1.
 */
public record Weights(double price, double reputation, double latency) {
    private static final double EPS = 1e-9;

    public Weights {
        if (!inRange(price) || !inRange(reputation) || !inRange(latency)) {
            throw new IllegalArgumentException("weights must be in [0, 1]: " + price + ", " + reputation + ", " + latency);
        }
        if (!sumToOne(price, reputation, latency)) {
            throw new IllegalArgumentException("weights must sum to 1: " + (price + reputation + latency));
        }
    }

    /** A weight on its own; false for NaN. */
    public static boolean inRange(double w) {
        return w >= 0 && w <= 1;
    }

    /** The rule this record enforces, for a caller that must refuse other weights before anything is changed. */
    public static boolean sumToOne(double price, double reputation, double latency) {
        return Math.abs(price + reputation + latency - 1.0) <= EPS;
    }
}
