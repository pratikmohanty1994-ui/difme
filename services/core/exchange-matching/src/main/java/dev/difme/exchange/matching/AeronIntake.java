package dev.difme.exchange.matching;

import io.aeron.Publication;
import io.aeron.logbuffer.BufferClaim;
import org.agrona.MutableDirectBuffer;

/**
 * Producer side over Aeron: opens and bids written in place into the publication's term buffer (claim/commit: zero
 * copy, no locks, no garbage once each publishing thread has its claim). The publication must be a concurrent one
 * ({@code Aeron.addPublication}) when several threads publish. {@code false}: back pressure, no subscriber (the engine
 * is not listening) or the publication closed; the caller sheds or retries, as with the ring.
 */
public final class AeronIntake implements Intake {
    private static final int ADMIN_RETRIES = 3;
    private final Publication publication;
    private final ThreadLocal<BufferClaim> claims = ThreadLocal.withInitial(BufferClaim::new);

    public AeronIntake(Publication publication) {
        this.publication = publication;
    }

    /** True once the engine's subscription is connected. */
    public boolean connected() {
        return publication.isConnected();
    }

    @Override
    public boolean open(long auctionId, long maxAcceptableMinor, long windowNanos) {
        BufferClaim c = claims.get();
        if (!claim(c, Wire.FRAME_BODY + Wire.OPEN_LENGTH)) return false;
        MutableDirectBuffer b = c.buffer();
        int o = c.offset();
        b.putInt(o + Wire.FRAME_TYPE, Wire.MSG_OPEN);
        o += Wire.FRAME_BODY;
        b.putLong(o + Wire.OPEN_AUCTION, auctionId);
        b.putLong(o + Wire.OPEN_MAX, maxAcceptableMinor);
        b.putLong(o + Wire.OPEN_WINDOW, windowNanos);
        c.commit();
        return true;
    }

    @Override
    public boolean bid(long auctionId, int nodeRef, long askMinor, double reputation, long latencyMicros) {
        BufferClaim c = claims.get();
        if (!claim(c, Wire.FRAME_BODY + Wire.BID_LENGTH)) return false;
        MutableDirectBuffer b = c.buffer();
        int o = c.offset();
        b.putInt(o + Wire.FRAME_TYPE, Wire.MSG_BID);
        o += Wire.FRAME_BODY;
        b.putLong(o + Wire.BID_AUCTION, auctionId);
        b.putLong(o + Wire.BID_ASK, askMinor);
        b.putLong(o + Wire.BID_LATENCY, latencyMicros);
        b.putDouble(o + Wire.BID_REPUTATION, reputation);
        b.putInt(o + Wire.BID_NODE, nodeRef);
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
