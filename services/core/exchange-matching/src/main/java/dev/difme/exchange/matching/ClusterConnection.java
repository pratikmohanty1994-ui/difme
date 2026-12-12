package dev.difme.exchange.matching;

import io.aeron.cluster.client.AeronCluster;
import org.agrona.CloseHelper;
import org.agrona.concurrent.EpochClock;

import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * A cluster client that comes back (ADR-018, ADR-032 step 3). AeronCluster follows a new leader by itself, but once its
 * session is gone (timed out, refused by a new leader, or every member restarted) the client stays closed for good.
 * This holder keeps one live client: the egress agent drives it ({@link #poll}) and, when the client has closed, starts
 * an asynchronous connect with a fresh context, backing off between failed attempts. Request threads read
 * {@link #current} and are refused (the caller sheds, 503) while there is no live client.
 *
 * <p>Threads: {@link #poll} only on the egress agent's thread; {@link #current} from any thread; {@link #close} after
 * the agent has stopped.
 */
public final class ClusterConnection implements AutoCloseable {
    static final long MIN_BACKOFF_MS = 100, MAX_BACKOFF_MS = 5_000;

    private final Supplier<AeronCluster.Context> contexts; // null: a fixed client, never replaced
    private final EpochClock clock;
    private final Consumer<String> log;
    private volatile AeronCluster current;
    private volatile boolean closed;
    private AeronCluster.AsyncConnect connecting;
    private long backoffMs = MIN_BACKOFF_MS, nextAttemptMs;
    private volatile long sessions, failures;

    private ClusterConnection(Supplier<AeronCluster.Context> contexts, AeronCluster fixed, EpochClock clock, Consumer<String> log) {
        this.contexts = contexts;
        this.current = fixed;
        this.clock = clock;
        this.log = log;
        if (fixed != null) sessions = 1;
    }

    /**
     * Connects on the first {@link #poll} and again whenever the client closes. {@code contexts} returns a new context
     * each time (a context is concluded by its connect and cannot be reused), with the egress listener set.
     */
    public static ClusterConnection reconnecting(Supplier<AeronCluster.Context> contexts, EpochClock clock, Consumer<String> log) {
        return new ClusterConnection(java.util.Objects.requireNonNull(contexts), null, clock, log);
    }

    /** One client, already connected, not replaced when it closes. */
    public static ClusterConnection of(AeronCluster client) {
        return new ClusterConnection(null, java.util.Objects.requireNonNull(client), System::currentTimeMillis, s -> { });
    }

    /** The client now, or null; it may close at any moment, and a closed client refuses every offer. */
    public AeronCluster current() {
        return current;
    }

    /** On the egress agent's thread: the live client, or null while (re)connecting. */
    public AeronCluster poll() {
        AeronCluster c = current;
        if (c != null && !c.isClosed()) return c;
        if (closed || contexts == null) return null;
        long now = clock.time();
        if (c != null) {
            current = null;
            CloseHelper.quietClose(c);           // releases its publication and subscription
            nextAttemptMs = now + backoffMs;     // the cluster may still be electing: not at once
            log.accept("cluster session lost; reconnecting in " + backoffMs + " ms");
        }
        if (connecting == null) {
            if (now < nextAttemptMs) return null;
            try {
                connecting = AeronCluster.asyncConnect(contexts.get());
            } catch (RuntimeException e) {
                failed(now, e);
                return null;
            }
        }
        AeronCluster next;
        try {
            next = connecting.poll();
        } catch (RuntimeException e) {          // timed out, refused, or no leader answered
            CloseHelper.quietClose(connecting);
            connecting = null;
            failed(now, e);
            return null;
        }
        if (next == null) return null;
        connecting = null;
        backoffMs = MIN_BACKOFF_MS;
        sessions++;
        current = next;
        log.accept("cluster session " + next.clusterSessionId() + " open, leader member " + next.leaderMemberId());
        return next;
    }

    private void failed(long now, RuntimeException e) {
        failures++;
        nextAttemptMs = now + backoffMs;
        log.accept("cluster connect failed (" + e.getClass().getSimpleName() + ": " + e.getMessage() + "); next try in " + backoffMs + " ms");
        backoffMs = Math.min(MAX_BACKOFF_MS, backoffMs * 2);
    }

    /** Sessions opened, the first included. */
    public long sessions() { return sessions; }

    /** Connect attempts that failed. */
    public long failures() { return failures; }

    @Override
    public void close() {
        closed = true;
        CloseHelper.quietCloseAll(connecting, current);
        connecting = null;
        current = null;
    }
}
