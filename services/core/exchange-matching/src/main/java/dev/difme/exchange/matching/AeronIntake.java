package dev.difme.exchange.matching;

import io.aeron.Publication;
import io.aeron.logbuffer.BufferClaim;

/**
 * Producer side over Aeron: opens and bids, one SBE message per fragment ({@link Wire}), written in place into the
 * publication's term buffer (claim/commit: zero copy, no locks, no garbage once each publishing thread has its claim
 * and encoders). The publication must be a concurrent one ({@code Aeron.addPublication}) when several threads publish.
 * {@code false}: back pressure, no subscriber (the engine is not listening) or the publication closed; the caller sheds
 * or retries, as with the ring.
 */
public final class AeronIntake implements Intake {
    private static final int ADMIN_RETRIES = 3;
    private final Publication publication;

    private static final class Producer {
        final BufferClaim claim = new BufferClaim();
        final Wire.Encoders encoders = new Wire.Encoders();
    }

    private final ThreadLocal<Producer> producers = ThreadLocal.withInitial(Producer::new);

    public AeronIntake(Publication publication) {
        this.publication = publication;
    }

    /** True once the engine's subscription is connected. */
    public boolean connected() {
        return publication.isConnected();
    }

    @Override
    public boolean open(long auctionId, long maxAcceptableMinor, long windowNanos) {
        Producer p = producers.get();
        BufferClaim c = p.claim;
        if (!claim(c, Wire.OPEN_LENGTH)) return false;
        p.encoders.open(c.buffer(), c.offset(), auctionId, maxAcceptableMinor, windowNanos);
        c.commit();
        return true;
    }

    @Override
    public boolean bid(long auctionId, int nodeRef, long askMinor, double reputation, long latencyMicros) {
        Producer p = producers.get();
        BufferClaim c = p.claim;
        if (!claim(c, Wire.BID_LENGTH)) return false;
        p.encoders.bid(c.buffer(), c.offset(), auctionId, nodeRef, askMinor, reputation, latencyMicros);
        c.commit();
        return true;
    }

    private boolean claim(BufferClaim c, int length) {
        for (int i = 0; i < ADMIN_RETRIES; i++) {
            long r = publication.tryClaim(length, c);
            if (r > 0) return true;
            if (r != Publication.ADMIN_ACTION) return false;   // BACK_PRESSURED, NOT_CONNECTED, CLOSED, MAX_POSITION_EXCEEDED
        }
        return false;
    }
}
