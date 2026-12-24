package dev.difme.exchange.matching;

import java.util.function.Consumer;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.EpochClock;

/**
 * The output side of the queryable archive (ADR-033 tier 4): writes every close the cluster sends, with its ranking,
 * into {@link JdbcProjection}. When the database refuses a batch (a conflict with another member's projector, a lost
 * connection, an outage), the closes that arrive are left alone until a backoff has passed, and the cluster is then
 * asked to resend from the first one not stored. The backoff keeps a database outage off the cluster's log. The cluster
 * retains its newest 1,024 records: an outage longer than that leaves the older closes out of this table (their inputs
 * are still in exchange_log).
 */
public final class CloseProjector implements Agent {
    static final long MIN_BACKOFF_MS = 1_000, MAX_BACKOFF_MS = 30_000;
    /**
     * How far before the newest stored close a start asks again. An earlier process, or another member's projector, may
     * have stored a close that arrived live while the ones before it were still being resent.
     */
    static final long START_OVERLAP = 256;

    private final JdbcProjection rows;
    private final EpochClock clock;
    private final Consumer<String> log;
    private final ClusterEgress egress;
    private long lost = Long.MAX_VALUE;   // the lowest close to ask for again
    private long retryAt = -1;            // when to ask (-1: nothing refused)
    private long backoffMs = MIN_BACKOFF_MS;

    public CloseProjector(JdbcProjection rows, EpochClock clock, Consumer<String> log) {
        this.rows = rows;
        this.clock = clock;
        this.log = log;
        this.egress = new ClusterEgress(new ClusterEgress.Sink() {
            @Override public void onClosed(int pack, long id, Ranking r) { }
            @Override public void onClosed(int pack, long id, Ranking r, long seq, long at, int bids) {
                closed(pack, id, r, seq, at, bids);
            }
        }, clock);
    }

    /** The cluster's output: the client's egress listener, to be attached to its connection. */
    public ClusterEgress egress() { return egress; }

    /** Asks for what the tables do not have yet; before the agent starts. */
    public void start() {
        egress.requestCatchUp(rows.lastSeq() - START_OVERLAP);
    }

    void closed(int pack, long id, Ranking r, long seq, long at, int bids) {
        if (retryAt >= 0) {
            lost = Math.min(lost, seq);
            return;
        }
        try {
            rows.closed(seq, id, pack, at, bids, r);
        } catch (IllegalStateException e) {
            refused(e);
        }
    }

    @Override
    public int doWork() {
        int work = egress.doWork();
        if (retryAt >= 0) {
            if (clock.time() < retryAt) return work;
            retryAt = -1;
            egress.requestCatchUp(lost - 1);
            lost = Long.MAX_VALUE;
            return work + 1;
        }
        if (work > 0) flush();
        return work;
    }

    void flush() {
        long before = rows.written();
        try {
            rows.flush();
            if (rows.written() > before) backoffMs = MIN_BACKOFF_MS;
        } catch (IllegalStateException e) {
            refused(e);
        }
    }

    private void refused(IllegalStateException e) {
        lost = Math.min(lost, rows.takeLostSeq());
        retryAt = clock.time() + backoffMs;
        log.accept("closes from " + lost + " refused (" + e.getMessage() + ": " + e.getCause() + "); asking for them again in "
                + backoffMs + " ms");
        backoffMs = Math.min(MAX_BACKOFF_MS, backoffMs * 2);
    }

    @Override
    public String roleName() {
        return "exchange-close-projector";
    }
}
