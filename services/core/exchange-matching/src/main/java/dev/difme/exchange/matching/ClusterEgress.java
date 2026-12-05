package dev.difme.exchange.matching;

import dev.difme.exchange.sbe.AuctionClosedDecoder;
import dev.difme.exchange.sbe.MessageHeaderDecoder;
import io.aeron.cluster.client.AeronCluster;
import io.aeron.cluster.client.EgressListener;
import io.aeron.logbuffer.Header;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.EpochClock;

/**
 * The clustered engine's output for one client (ADR-033 L2): an Agent that polls the cluster's egress, decodes each
 * AuctionClosed and hands its ranking to the sink on this thread, and keeps the client's session alive. Leader changes
 * are followed by the client itself (AeronCluster reconnects its ingress to the new leader).
 */
public final class ClusterEgress implements Agent, EgressListener {
    /** A closed auction of pack {@code pack}; the ranking is valid only during the call. */
    @FunctionalInterface
    public interface Sink {
        void onClosed(int pack, long auctionId, Ranking ranking);
    }

    private static final long KEEPALIVE_MS = 1_000;
    private AeronCluster cluster;
    private final Sink sink;
    private final EpochClock clock;
    private long nextKeepAlive;
    private final MessageHeaderDecoder header = new MessageHeaderDecoder();
    private final AuctionClosedDecoder closed = new AuctionClosedDecoder();
    private final Decoded ranking = new Decoded();

    public ClusterEgress(Sink sink, EpochClock clock) {
        this.sink = sink;
        this.clock = clock;
    }

    /** Set once the client is connected (the client's context takes this listener before it exists). */
    public void attach(AeronCluster cluster) {
        this.cluster = cluster;
    }

    @Override
    public int doWork() {
        if (cluster == null || cluster.isClosed()) return 0;
        int work = cluster.pollEgress();
        long now = clock.time();
        if (now >= nextKeepAlive && cluster.sendKeepAlive()) {
            nextKeepAlive = now + KEEPALIVE_MS;
            work++;
        }
        return work;
    }

    @Override
    public String roleName() {
        return "matching-cluster-egress";
    }

    @Override
    public void onMessage(long clusterSessionId, long timestamp, DirectBuffer b, int offset, int length, Header h) {
        if (length < MessageHeaderDecoder.ENCODED_LENGTH) return;
        header.wrap(b, offset);
        if (header.schemaId() != MessageHeaderDecoder.SCHEMA_ID || header.templateId() != AuctionClosedDecoder.TEMPLATE_ID) return;
        closed.wrapAndApplyHeader(b, offset, header);
        long auctionId = closed.auctionId();
        closed.bids();
        int pack = closed.pack();
        ranking.load(closed.ranking());
        sink.onClosed(pack, auctionId, ranking);
    }

    /** The decoded ranking, copied into preallocated arrays that grow only when a bigger auction arrives. */
    private static final class Decoded implements Ranking {
        int ranked;
        int[] node = new int[16];
        long[] ask = new long[16];
        double[] score = new double[16];

        void load(AuctionClosedDecoder.RankingDecoder g) {
            int n = g.count();
            if (n > node.length) {
                node = new int[n];
                ask = new long[n];
                score = new double[n];
            }
            int i = 0;
            while (g.hasNext()) {
                g.next();
                node[i] = g.nodeRef();
                ask[i] = g.askMinor();
                score[i] = g.score();
                i++;
            }
            ranked = n;
        }

        @Override public int ranked() { return ranked; }
        @Override public int node(int rank) { return node[rank]; }
        @Override public long ask(int rank) { return ask[rank]; }
        @Override public double score(int rank) { return score[rank]; }
    }
}
