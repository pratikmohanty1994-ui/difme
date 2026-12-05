package dev.difme.exchange.matching;

/**
 * Where auction opens and bids enter the matching engine: straight onto its ring ({@link MatchingIntake}, same process)
 * or over an Aeron stream ({@link AeronIntake}). {@code false} is backpressure (or no engine listening): shed or retry.
 */
public interface Intake {
    boolean open(long auctionId, long maxAcceptableMinor, long windowNanos);

    boolean bid(long auctionId, int nodeRef, long askMinor, double reputation, long latencyMicros);
}
