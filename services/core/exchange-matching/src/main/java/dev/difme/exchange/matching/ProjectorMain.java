package dev.difme.exchange.matching;

import io.aeron.Aeron;
import io.aeron.archive.client.AeronArchive;
import io.aeron.cluster.client.AeronCluster;
import org.agrona.concurrent.Agent;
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
 * "0=localhost:9010"), DIFME_PROJECTOR_BATCH (rows per transaction, 256).
 */
public final class ProjectorMain {
    private ProjectorMain() {}

    public static void main(String[] args) throws Exception {
        var env = System.getenv();
        String aeronDir = env.getOrDefault("DIFME_ENGINE_DIR", "/var/lib/difme-engine") + "/aeron";
        String url = env.getOrDefault("DIFME_PROJECTOR_JDBC_URL", "jdbc:postgresql://yb-tservers.database-tier.svc:5433/difme");
        String user = env.getOrDefault("DIFME_PROJECTOR_USER", "difme"), password = env.getOrDefault("DIFME_PROJECTOR_PASSWORD", "");
        String ingress = env.getOrDefault("DIFME_PROJECTOR_INGRESS", "0=localhost:9010");
        int batch = Integer.parseInt(env.getOrDefault("DIFME_PROJECTOR_BATCH", "256"));

        awaitDriver(aeronDir);
        try (ShutdownSignalBarrier barrier = new ShutdownSignalBarrier();
             Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(aeronDir));
             AeronArchive archive = AeronArchive.connect(new AeronArchive.Context().aeron(aeron).ownsAeronClient(false)
                     .controlRequestChannel("aeron:ipc?term-length=64k").controlResponseChannel("aeron:ipc?term-length=64k"));
             JdbcProjection logRows = new JdbcProjection(url, user, password, batch);
             JdbcProjection closeRows = new JdbcProjection(url, user, password, batch)) {
            LogProjector log = new LogProjector(archive, aeron, logRows, "aeron:ipc?term-length=1m", 3001);
            ClusterEgress egress = new ClusterEgress(new ClusterEgress.Sink() {
                @Override public void onClosed(int pack, long id, Ranking r) { }
                @Override public void onClosed(int pack, long id, Ranking r, long seq, long at, int bids) {
                    closeRows.closed(seq, id, pack, at, bids, r);
                }
            }, new SystemEpochClock());
            // a new session whenever the old one is gone (ADR-018); it asks for the closes after the last one written
            ClusterConnection cluster = ClusterConnection.reconnecting(() -> new AeronCluster.Context().aeronDirectoryName(aeronDir)
                    .egressListener(egress).ingressChannel("aeron:udp?term-length=1m").ingressEndpoints(ingress)
                    .egressChannel("aeron:udp?term-length=1m|endpoint=localhost:0"), new SystemEpochClock(),
                    m -> System.out.println("close projector: " + m));
            egress.attach(cluster);
            egress.requestCatchUp(closeRows.lastSeq());
            Agent closes = new Agent() {
                public int doWork() {
                    int w = egress.doWork();
                    if (w > 0) closeRows.flush();
                    return w;
                }
                public String roleName() { return "exchange-close-projector"; }
            };
            var idle = new BackoffIdleStrategy(100, 10, 1_000, 10_000_000);
            AgentRunner logRunner = new AgentRunner(idle, e -> System.out.println("projector: " + e), null, log);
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

    /** The member's media driver is up once its CnC file exists (the sidecar may start first). */
    private static void awaitDriver(String aeronDir) throws InterruptedException {
        java.io.File cnc = new java.io.File(aeronDir, "cnc.dat");
        while (!cnc.exists()) Thread.sleep(1_000);
    }
}
