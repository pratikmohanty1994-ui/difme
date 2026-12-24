package dev.difme.exchange.matching;

import dev.difme.exchange.kernel.Weights;
import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.archive.client.AeronArchive;
import io.aeron.cluster.ClusteredMediaDriver;
import io.aeron.cluster.ConsensusModule;
import io.aeron.cluster.service.ClusteredServiceContainer;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.agrona.CloseHelper;
import org.agrona.ErrorHandler;
import org.agrona.concurrent.AgentTerminationException;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.NoOpLock;
import org.agrona.concurrent.ShutdownSignalBarrier;

/**
 * One member of the matching cluster (ADR-032 step 3): media driver, archive, consensus module and the
 * {@link ClusteredMatching} service in one process, state on disk under {@code dir} (log recordings, snapshots), so a
 * restarted member catches up from its own archive and the leader. Ports per member: ingress 9010, consensus 9011,
 * log 9012, archive control 9014 (catch-up picks one).
 *
 * <p>Packs start with equal weights; exchange-svc retunes every pack through the log when it connects, so the weights
 * the engine ranks with are always the operator's, and identical on every member.
 *
 * <p>Environment for {@link #main}: {@code DIFME_ENGINE_HOSTS} (members' host names in member-id order, comma
 * separated), {@code DIFME_ENGINE_MEMBER_ID} (default: the ordinal at the end of the host name, as a StatefulSet
 * names its pods), {@code DIFME_ENGINE_DIR}, {@code DIFME_ENGINE_PACKS} (number of vertical packs, default 9),
 * {@code DIFME_ENGINE_MAX_AUCTIONS} (default 4096), {@code DIFME_ENGINE_BIDS_PER_AUCTION} (default 256),
 * {@code DIFME_ENGINE_SNAPSHOT_MINUTES} (default 10: whichever member leads asks for a snapshot this often, and every
 * member writes one at the same log position, so a restart replays at most that much log), {@code DIFME_ENGINE_KEEP_SNAPSHOTS} (default 2: after each snapshot the log before the second-newest one is
 * purged, {@link LogRetention}).
 */
public final class EngineNode implements AutoCloseable {
    public static final int INGRESS = 9010, CONSENSUS = 9011, LOG = 9012, ARCHIVE = 9014;
    static final int SEGMENT_BYTES = 16 * 1024 * 1024;

    public record Config(int memberId, List<String> hosts, Path dir, int packs, int maxAuctions, int bidsPerAuction, int portOffset) {
        public Config {
            if (memberId < 0 || memberId >= hosts.size()) throw new IllegalArgumentException("member " + memberId + " of " + hosts);
            if (packs <= 0 || maxAuctions <= 0 || bidsPerAuction <= 0) throw new IllegalArgumentException("sizes must be positive");
        }

        int port(int p) { return p + portOffset; }

        /** "id,ingress,consensus,log,catchup,archive|..." for Aeron Cluster. */
        String members() {
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < hosts.size(); i++) {
                String h = hosts.get(i);
                if (i > 0) b.append('|');
                b.append(i).append(',').append(h).append(':').append(port(INGRESS)).append(',').append(h).append(':').append(port(CONSENSUS))
                        .append(',').append(h).append(':').append(port(LOG)).append(',').append(h).append(":0,").append(h).append(':')
                        .append(port(ARCHIVE));
            }
            return b.toString();
        }

        /** What a client passes as its ingress endpoints: "0=host:9010,1=…". */
        public String ingressEndpoints() {
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < hosts.size(); i++) b.append(i > 0 ? "," : "").append(i).append('=').append(hosts.get(i)).append(':').append(port(INGRESS));
            return b.toString();
        }
    }

    private final ClusteredMediaDriver node;
    private final ClusteredServiceContainer container;
    private final ClusteredMatching service;
    private final AeronArchive.Context archiveClient;
    private final java.io.File clusterDir;

    private EngineNode(ClusteredMediaDriver node, ClusteredServiceContainer container, ClusteredMatching service,
                       AeronArchive.Context archiveClient, java.io.File clusterDir) {
        this.node = node;
        this.container = container;
        this.service = service;
        this.archiveClient = archiveClient;
        this.clusterDir = clusterDir;
    }

    /** Log retention (ADR-033): purges this member's log before its {@code keep}-th newest snapshot; see {@link LogRetention}. */
    public long purgeLog(int keep) {
        try (AeronArchive a = AeronArchive.connect(archiveClient.clone())) {
            return LogRetention.purge(clusterDir, a, keep);
        }
    }

    public static EngineNode launch(Config c) {
        return launch(c, why -> { });
    }

    /**
     * {@code onEnd} hears when a part of the member ends for good: Aeron ends the archive, the consensus module or the
     * service when a stall of the machine outlasts its timeouts, and the rest of the process stays up without it. Such a
     * member answers nobody, so its process has to stop and start again.
     */
    static EngineNode launch(Config c, Consumer<String> onEnd) {
        ErrorHandler errors = e -> {
            if (e instanceof AgentTerminationException) onEnd.accept(e.toString());
        };
        String host = c.hosts().get(c.memberId());
        String aeronDir = c.dir().resolve("aeron").toString();
        var idle = new BackoffIdleStrategy(100, 10, 1_000, 1_000_000); // small shared hosts; a pinned core in production
        MediaDriver.Context md = new MediaDriver.Context().aeronDirectoryName(aeronDir).threadingMode(ThreadingMode.SHARED)
                .sharedIdleStrategy(idle).termBufferSparseFile(true).dirDeleteOnStart(true).dirDeleteOnShutdown(true)
                .errorHandler(errors).terminationHook(() -> onEnd.accept("media driver terminated"));
        Archive.Context archive = new Archive.Context().aeronDirectoryName(aeronDir).archiveDir(c.dir().resolve("archive").toFile())
                .controlChannel("aeron:udp?endpoint=" + host + ":" + c.port(ARCHIVE)).localControlChannel("aeron:ipc?term-length=64k")
                .replicationChannel("aeron:udp?endpoint=" + host + ":0").recordingEventsEnabled(false)
                .segmentFileLength(SEGMENT_BYTES)   // retention purges whole segments: 16 MiB steps, not the 128 MiB default
                .threadingMode(ArchiveThreadingMode.SHARED).idleStrategySupplier(() -> new BackoffIdleStrategy(100, 10, 1_000, 1_000_000))
                .archiveId(c.memberId()).errorHandler(errors);
        AeronArchive.Context archiveClient = new AeronArchive.Context().lock(NoOpLock.INSTANCE)
                .controlRequestChannel(archive.localControlChannel()).controlRequestStreamId(archive.localControlStreamId())
                .controlResponseChannel(archive.localControlChannel()).aeronDirectoryName(aeronDir);
        ConsensusModule.Context cm = new ConsensusModule.Context().clusterMemberId(c.memberId()).clusterMembers(c.members())
                .clusterDir(c.dir().resolve("cluster").toFile()).archiveContext(archiveClient.clone()).ingressChannel("aeron:udp")
                .logChannel("aeron:udp?term-length=1m").replicationChannel("aeron:udp?endpoint=" + host + ":0")
                .aeronDirectoryName(aeronDir).idleStrategySupplier(() -> new BackoffIdleStrategy(100, 10, 1_000, 1_000_000))
                .errorHandler(errors).terminationHook(() -> onEnd.accept("consensus module terminated"));
        ClusteredMediaDriver node = ClusteredMediaDriver.launch(md, archive, cm);
        Weights[] w = new Weights[c.packs()];
        long[] caps = new long[c.packs()];
        Arrays.fill(w, new Weights(0.4, 0.3, 0.3));
        Arrays.fill(caps, 50_000);
        ClusteredMatching service = new ClusteredMatching(w, caps, c.maxAuctions(), c.bidsPerAuction());
        ClusteredServiceContainer container = ClusteredServiceContainer.launch(new ClusteredServiceContainer.Context()
                .aeronDirectoryName(aeronDir).archiveContext(archiveClient.clone()).clusterDir(c.dir().resolve("cluster").toFile())
                .clusteredService(service).idleStrategySupplier(() -> new BackoffIdleStrategy(100, 10, 1_000, 1_000_000))
                .errorHandler(errors).terminationHook(() -> onEnd.accept("matching service terminated")));
        return new EngineNode(node, container, service, archiveClient, c.dir().resolve("cluster").toFile());
    }

    public ClusteredMatching service() {
        return service;
    }

    @Override
    public void close() {
        CloseHelper.closeAll(container, node);
    }

    io.aeron.archive.Archive archive() {
        return node.archive();
    }

    /** Waits until this host's name leads here: a new pod's name is published after it starts, or still leads to the old one. */
    static boolean awaitOwnName(String host, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        do {
            try {
                if (java.net.NetworkInterface.getByInetAddress(java.net.InetAddress.getByName(host)) != null) return true;
            } catch (java.io.IOException notYet) {
                // asked again below
            }
            Thread.sleep(500);
        } while (System.currentTimeMillis() < deadline);
        System.out.println(host + " doesn't lead to this host yet; starting anyway");
        return false;
    }

    static int ordinal(String hostname) {
        int i = hostname.length();
        while (i > 0 && Character.isDigit(hostname.charAt(i - 1))) i--;
        if (i == hostname.length()) throw new IllegalArgumentException("no ordinal at the end of " + hostname + "; set DIFME_ENGINE_MEMBER_ID");
        return Integer.parseInt(hostname.substring(i));
    }

    public static void main(String[] args) throws Exception {
        var env = System.getenv();
        List<String> hosts = Arrays.stream(env.getOrDefault("DIFME_ENGINE_HOSTS", "localhost").split(",")).map(String::strip).toList();
        int member = env.containsKey("DIFME_ENGINE_MEMBER_ID") ? Integer.parseInt(env.get("DIFME_ENGINE_MEMBER_ID"))
                : hosts.size() == 1 ? 0 : ordinal(java.net.InetAddress.getLocalHost().getHostName());
        Config c = new Config(member, hosts, Path.of(env.getOrDefault("DIFME_ENGINE_DIR", "/var/lib/difme-engine")),
                Integer.parseInt(env.getOrDefault("DIFME_ENGINE_PACKS", "9")),
                Integer.parseInt(env.getOrDefault("DIFME_ENGINE_MAX_AUCTIONS", "4096")),
                Integer.parseInt(env.getOrDefault("DIFME_ENGINE_BIDS_PER_AUCTION", "256")), 0);
        // the barrier is closed last: it releases the signal handler once the member has shut down
        long every = Long.parseLong(env.getOrDefault("DIFME_ENGINE_SNAPSHOT_MINUTES", "10"));
        int keep = Integer.parseInt(env.getOrDefault("DIFME_ENGINE_KEEP_SNAPSHOTS", "2"));
        var snapshots = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "engine-snapshot");
            t.setDaemon(true);
            return t;
        });
        awaitOwnName(hosts.get(member), 60_000);
        var ended = new AtomicReference<String>();
        try (ShutdownSignalBarrier barrier = new ShutdownSignalBarrier(); EngineNode n = launch(c, why -> {
            if (ended.compareAndSet(null, why)) System.out.println("member stops, to start again: " + why);
            barrier.signal();
        })) {
            System.out.printf("matching cluster member %d of %s up (ingress %s)%n", member, hosts, c.ingressEndpoints());
            if (every > 0) {
                java.io.File clusterDir = c.dir().resolve("cluster").toFile();
                var quiet = new java.io.PrintStream(java.io.OutputStream.nullOutputStream());
                snapshots.scheduleWithFixedDelay(() -> {
                    // the leader takes it and every member writes its own copy at the same log position (ADR-018)
                    if (n.service().role() == io.aeron.cluster.service.Cluster.Role.LEADER) {
                        try {
                            System.out.println(io.aeron.cluster.ClusterTool.snapshot(clusterDir, quiet) ? "snapshot taken" : "snapshot not taken");
                        } catch (RuntimeException e) {
                            System.out.println("snapshot not taken: " + e.getMessage());
                        }
                    }
                    try {   // every member purges its own log (the leader's snapshot is taken on all of them)
                        long start = n.purgeLog(keep);
                        if (start > 0) System.out.println("log purged before position " + start);
                    } catch (RuntimeException e) {
                        System.out.println("log not purged: " + e.getMessage());
                    }
                }, every, every, java.util.concurrent.TimeUnit.MINUTES);
            }
            barrier.await();
        } finally {
            snapshots.shutdownNow();
        }
        if (ended.get() != null) System.exit(1);
    }
}
