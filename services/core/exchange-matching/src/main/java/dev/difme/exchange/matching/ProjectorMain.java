package dev.difme.exchange.matching;

import io.aeron.Aeron;
import io.aeron.archive.client.AeronArchive;
import io.aeron.cluster.client.AeronCluster;
import org.agrona.concurrent.AgentRunner;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.ShutdownSignalBarrier;
import org.agrona.concurrent.SystemEpochClock;

/**
 * The exchange's projector (ADR-033 tier 4), run beside a matching-cluster member (a sidecar in its pod, sharing the
 * member's volume): it talks to the member's own media driver and archive over IPC, replays the member's log recording
 * into YugabyteDB ({@link LogProjector}) and, as a client of the cluster, writes every close and its ranking (resuming
 * with CatchUp from the last sequence stored). Every member's projector writes the same rows; the keys make the second
 * write a no-op.
 *
 * <p>Environment: DIFME_ENGINE_DIR (the member's directory, /var/lib/difme-engine), DIFME_PROJECTOR_JDBC_URL,
 * DIFME_PROJECTOR_USER, DIFME_PROJECTOR_PASSWORD, DIFME_PROJECTOR_INGRESS (the cluster's ingress endpoints,
 * "0=localhost:9010"), DIFME_PROJECTOR_EGRESS (where the members answer this process, host:port, port 0 picks one:
 * the pod's own address, never localhost, once there are several members), DIFME_PROJECTOR_BATCH (rows per transaction, 256).
 */
public final class ProjectorMain {
    /** The driver's heartbeat is written about once a second; older than this it is dead or badly starved. */
    private static final long DRIVER_HEARTBEAT_MS = 3_000;

    private ProjectorMain() {}

    public static void main(String[] args) throws Exception {
        var env = System.getenv();
        String aeronDir = env.getOrDefault("DIFME_ENGINE_DIR", "/var/lib/difme-engine") + "/aeron";
        String url = env.getOrDefault("DIFME_PROJECTOR_JDBC_URL", "jdbc:postgresql://yb-tservers.database-tier.svc:5433/difme");
        String user = env.getOrDefault("DIFME_PROJECTOR_USER", "difme"), password = env.getOrDefault("DIFME_PROJECTOR_PASSWORD", "");
        String ingress = env.getOrDefault("DIFME_PROJECTOR_INGRESS", "0=localhost:9010");
        String answerAt = egressEndpoint(env.getOrDefault("DIFME_PROJECTOR_EGRESS", "localhost:0"), ingress);
        int batch = Integer.parseInt(env.getOrDefault("DIFME_PROJECTOR_BATCH", "256"));

        awaitDriver(aeronDir, DRIVER_HEARTBEAT_MS);
        try (ShutdownSignalBarrier barrier = new ShutdownSignalBarrier();
             Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(aeronDir).errorHandler(e -> {
                 System.out.println("projector: " + e);
                 if (e instanceof io.aeron.exceptions.TimeoutException) barrier.signal();    // its client is closed: start again
             }));
             AeronArchive archive = AeronArchive.connect(new AeronArchive.Context().aeron(aeron).ownsAeronClient(false)
                     .controlRequestChannel("aeron:ipc?term-length=64k").controlResponseChannel("aeron:ipc?term-length=64k"));
             JdbcProjection logRows = new JdbcProjection(url, user, password, batch);
             JdbcProjection closeRows = new JdbcProjection(url, user, password, batch)) {
            LogProjector log = new LogProjector(archive, aeron, logRows, "aeron:ipc?term-length=1m", 3001);
            CloseProjector closes = new CloseProjector(closeRows, new SystemEpochClock(), m -> System.out.println("close projector: " + m));
            ClusterEgress egress = closes.egress();
            // a new session whenever the old one is gone (ADR-018); it asks for the closes after the last one written
            ClusterConnection cluster = ClusterConnection.reconnecting(() -> new AeronCluster.Context().aeronDirectoryName(aeronDir)
                    .egressListener(egress).ingressChannel("aeron:udp?term-length=1m").ingressEndpoints(ingress)
                    .egressChannel("aeron:udp?term-length=1m|endpoint=" + answerAt), new SystemEpochClock(),
                    m -> System.out.println("close projector: " + m));
            egress.attach(cluster);
            closes.start();
            var idle = new BackoffIdleStrategy(100, 10, 1_000, 10_000_000);
            AgentRunner logRunner = new AgentRunner(idle, stopWithoutArchive(archive, barrier::signal), null, log);
            AgentRunner closeRunner = new AgentRunner(new BackoffIdleStrategy(100, 10, 1_000, 10_000_000),
                    e -> System.out.println("close projector: " + e), null, closes);
            AgentRunner.startOnThread(logRunner);
            AgentRunner.startOnThread(closeRunner);
            System.out.printf("projector up: log position %d, close sequence %d, %s%n", logRows.lastPosition(), closeRows.lastSeq(), url);
            barrier.await();
            closeRunner.close();
            logRunner.close();
            cluster.close();
        }
    }

    /**
     * The archive's client closes for good when it loses its session (a stall longer than the session's timeout, an
     * archive that restarted): every later request fails, so the process ends and starts again with a new one.
     */
    static org.agrona.ErrorHandler stopWithoutArchive(AeronArchive archive, Runnable stop) {
        return e -> {
            System.out.println("projector: " + e);
            if (archive.state() == AeronArchive.State.CLOSED) stop.run();
        };
    }

    /**
     * The address the members answer at. The client asks one member, whichever connects first; a follower answers with
     * where the leader is, and the leader opens the session. On localhost those answers stay in the pod that sends them,
     * so with several members the projector would connect only when its own member leads and happens to be asked first.
     */
    static String egressEndpoint(String endpoint, String ingress) {
        String host = endpoint.substring(0, Math.max(0, endpoint.lastIndexOf(':')));
        boolean loopback = host.isEmpty() || host.equals("localhost") || host.startsWith("127.") || host.equals("[::1]");
        if (loopback && ingress.contains(",")) {
            throw new IllegalArgumentException("DIFME_PROJECTOR_EGRESS is '" + endpoint + "': with several members they must reach it from other hosts");
        }
        return endpoint;
    }

    /**
     * Waits for a media driver that is running. After a member was killed its directory is still on the volume, with a
     * heartbeat only seconds old: the projector would attach to the dead driver, time out and exit. So the heartbeat must
     * be fresh twice, further apart than it may be old.
     */
    static void awaitDriver(String aeronDir, long maxAgeMs) throws InterruptedException {
        java.io.File dir = new java.io.File(aeronDir);
        while (true) {
            if (io.aeron.CommonContext.isDriverActive(dir, maxAgeMs, m -> { })) {
                Thread.sleep(maxAgeMs + 500);
                if (io.aeron.CommonContext.isDriverActive(dir, maxAgeMs, m -> { })) return;
            }
            Thread.sleep(500);
        }
    }
}
