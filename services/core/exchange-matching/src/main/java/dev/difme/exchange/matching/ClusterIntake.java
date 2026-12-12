package dev.difme.exchange.matching;

import dev.difme.exchange.kernel.Weights;
import dev.difme.exchange.sbe.MessageHeaderEncoder;
import dev.difme.exchange.sbe.RetuneEncoder;
import io.aeron.Publication;
import io.aeron.cluster.client.AeronCluster;
import io.aeron.logbuffer.BufferClaim;

/**
 * Opens, bids and retunes for one vertical pack into the clustered engine ({@link ClusteredMatching}, ADR-032 step 3)
 * through the cluster's ingress. Many request threads may publish: each claims its own space in the ingress
 * publication (the client must be connected with a non-exclusive ingress, {@code isIngressExclusive(false)}) and
 * writes the SBE message in place after the cluster's session header: no copy, no lock, no garbage. {@code false}:
 * back pressure, no leader right now (an election) or no live client (between sessions, {@link ClusterConnection});
 * the caller sheds or retries.
 */
public final class ClusterIntake implements Intake {
    private static final int ADMIN_RETRIES = 3;
    private final ClusterConnection connection;
    private final int pack;

    private static final class Producer {
        final BufferClaim claim = new BufferClaim();
        final Wire.Encoders encoders = new Wire.Encoders();
        final MessageHeaderEncoder header = new MessageHeaderEncoder();
        final RetuneEncoder retune = new RetuneEncoder();
        final org.agrona.ExpandableArrayBuffer stateBuf = new org.agrona.ExpandableArrayBuffer(1024);
    }

    private final ThreadLocal<Producer> producers = ThreadLocal.withInitial(Producer::new);

    /** Through whichever client is live: refused while the connection is between sessions. */
    public ClusterIntake(ClusterConnection connection, int pack) {
        this.connection = connection;
        this.pack = pack;
    }

    public ClusterIntake(AeronCluster cluster, int pack) {
        this(ClusterConnection.of(cluster), pack);
    }

    @Override
    public boolean open(long auctionId, long maxAcceptableMinor, long windowNanos) {
        Producer p = producers.get();
        if (!claim(p.claim, Wire.OPEN_LENGTH)) return false;
        p.encoders.open(p.claim.buffer(), payload(p.claim), auctionId, maxAcceptableMinor, windowNanos, pack);
        p.claim.commit();
        return true;
    }

    @Override
    public boolean bid(long auctionId, int nodeRef, long askMinor, double reputation, long latencyMicros) {
        Producer p = producers.get();
        if (!claim(p.claim, Wire.BID_LENGTH)) return false;
        p.encoders.bid(p.claim.buffer(), payload(p.claim), auctionId, nodeRef, askMinor, reputation, latencyMicros);
        p.claim.commit();
        return true;
    }

    /** The pack's new weights and latency cap, applied by every member at the same log position. */
    public boolean retune(Weights w, long latencyMaxMicros) {
        Producer p = producers.get();
        int length = MessageHeaderEncoder.ENCODED_LENGTH + RetuneEncoder.BLOCK_LENGTH;
        if (!claim(p.claim, length)) return false;
        p.retune.wrapAndApplyHeader(p.claim.buffer(), payload(p.claim), p.header).price(w.price()).reputation(w.reputation())
                .latency(w.latency()).latencyMaxMicros(latencyMaxMicros).pack(pack);
        p.claim.commit();
        return true;
    }

    /** A CLOB order into the pack's book (side 0 a partner's offer, 1 a buyer's intent); false is back pressure. */
    public boolean place(long orderId, int side, int owner, int priceBps, long quantityMinor, long maxTicketMinor, boolean immediateOrCancel) {
        Producer p = producers.get();
        if (!claim(p.claim, Wire.PLACE_LENGTH)) return false;
        p.encoders.place(p.claim.buffer(), payload(p.claim), pack, orderId, side, owner, priceBps, quantityMinor, maxTicketMinor, immediateOrCancel);
        p.claim.commit();
        return true;
    }

    /** Cancels a resting CLOB order; false is back pressure. */
    public boolean cancelOrder(long orderId) {
        Producer p = producers.get();
        if (!claim(p.claim, Wire.CANCEL_LENGTH)) return false;
        p.encoders.cancel(p.claim.buffer(), payload(p.claim), pack, orderId);
        p.claim.commit();
        return true;
    }

    /**
     * A state record (ADR-033 L2) into the log; false is back pressure or a record too large. Not on the matching
     * path: offered (copied) rather than claimed, since its length is known only once encoded.
     */
    public boolean state(int kind, String key, String body) {
        Producer p = producers.get();
        int length = p.encoders.state(p.stateBuf, 0, kind, key, body);
        if (length > Wire.STATE_MAX) return false;
        AeronCluster cluster = connection.current();
        if (cluster == null) return false;
        for (int i = 0; i < ADMIN_RETRIES; i++) {
            long r = cluster.offer(p.stateBuf, 0, length);
            if (r > 0) return true;
            if (r != Publication.ADMIN_ACTION) return false;
        }
        return false;
    }

    /** AeronCluster.tryClaim writes the session header; the message follows it. */
    private static int payload(BufferClaim c) {
        return c.offset() + AeronCluster.SESSION_HEADER_LENGTH;
    }

    private boolean claim(BufferClaim c, int length) {
        AeronCluster cluster = connection.current();
        if (cluster == null) return false;
        for (int i = 0; i < ADMIN_RETRIES; i++) {
            long r = cluster.tryClaim(length, c);
            if (r > 0) return true;
            if (r != Publication.ADMIN_ACTION) return false;
        }
        return false;
    }
}
