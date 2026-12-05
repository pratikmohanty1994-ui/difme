package dev.difme.exchange.matching;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import dev.difme.exchange.kernel.BidBook;
import dev.difme.exchange.kernel.Weights;
import dev.difme.exchange.sbe.AuctionClosedDecoder;
import dev.difme.exchange.sbe.MessageHeaderDecoder;
import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.archive.client.AeronArchive;
import io.aeron.cluster.ClusteredMediaDriver;
import io.aeron.cluster.ConsensusModule;
import io.aeron.cluster.client.AeronCluster;
import io.aeron.cluster.service.Cluster;
import io.aeron.cluster.service.ClusteredServiceContainer;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.agrona.CloseHelper;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.NoOpLock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Three members, as in production (ADR-033): bids are on a majority before the engine acts, so when the leader dies in
 * the middle of an auction a follower is elected with the same book, takes the rest of the bids and closes the auction
 * with the ranking the kernel gives for all of them.
 */
class ClusterFailoverTest {
    static final Weights W = new Weights(0.6, 0.25, 0.15);
    static final long LMAX = 50_000, HOUR_NS = TimeUnit.HOURS.toNanos(1);
    static final int MEMBERS = 3;

    final ClusteredMatchingTest.JumpClock clock = new ClusteredMatchingTest.JumpClock();
    final ClusteredMediaDriver[] nodes = new ClusteredMediaDriver[MEMBERS];
    final ClusteredServiceContainer[] containers = new ClusteredServiceContainer[MEMBERS];
    final ClusteredMatching[] services = new ClusteredMatching[MEMBERS];
    final List<Throwable> errors = new CopyOnWriteArrayList<>();
    final List<long[]> ranking = new CopyOnWriteArrayList<>();
    volatile long closedId = -1;
    MediaDriver clientDriver;
    AeronCluster client;
    final ExpandableArrayBuffer buf = new ExpandableArrayBuffer(128);
    final Wire.Encoders enc = new Wire.Encoders();
    final int base = 24000 + (int) (ProcessHandle.current().pid() % 1000) * 20;

    int port(int member, int offset) { return base + member * 5 + offset; }

    String members() {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < MEMBERS; i++) {
            if (i > 0) b.append('|');
            b.append(i).append(",localhost:").append(port(i, 0)).append(",localhost:").append(port(i, 1)).append(",localhost:")
                    .append(port(i, 2)).append(",localhost:0,localhost:").append(port(i, 4));
        }
        return b.toString();
    }

    void startMember(int i, Path dir) {
        String aeronDir = dir.resolve("aeron-" + i).toString();
        MediaDriver.Context md = new MediaDriver.Context().aeronDirectoryName(aeronDir).threadingMode(ThreadingMode.SHARED)
                .termBufferSparseFile(true).dirDeleteOnStart(true).dirDeleteOnShutdown(true);
        Archive.Context archive = new Archive.Context().aeronDirectoryName(aeronDir).archiveDir(dir.resolve("archive-" + i).toFile())
                .controlChannel("aeron:udp?endpoint=localhost:" + port(i, 4)).localControlChannel("aeron:ipc?term-length=64k")
                .replicationChannel("aeron:udp?endpoint=localhost:0").recordingEventsEnabled(false)
                .threadingMode(ArchiveThreadingMode.SHARED).archiveId(i);
        AeronArchive.Context archiveClient = new AeronArchive.Context().lock(NoOpLock.INSTANCE)
                .controlRequestChannel(archive.localControlChannel()).controlRequestStreamId(archive.localControlStreamId())
                .controlResponseChannel(archive.localControlChannel()).aeronDirectoryName(aeronDir);
        ConsensusModule.Context cm = new ConsensusModule.Context().clusterMemberId(i).clusterMembers(members())
                .clusterDir(dir.resolve("cluster-" + i).toFile()).archiveContext(archiveClient.clone()).ingressChannel("aeron:udp")
                .logChannel("aeron:udp?term-length=256k").replicationChannel("aeron:udp?endpoint=localhost:0")
                .aeronDirectoryName(aeronDir).clusterClock(clock).sessionTimeoutNs(TimeUnit.DAYS.toNanos(1));
        nodes[i] = ClusteredMediaDriver.launch(md, archive, cm);
        services[i] = new ClusteredMatching(W, LMAX, 64, 16);
        containers[i] = ClusteredServiceContainer.launch(new ClusteredServiceContainer.Context().aeronDirectoryName(aeronDir)
                .archiveContext(archiveClient.clone()).clusterDir(dir.resolve("cluster-" + i).toFile())
                .clusteredService(services[i]).errorHandler(errors::add));
    }

    @AfterEach
    void tearDown() {
        CloseHelper.quietClose(client);
        for (int i = 0; i < MEMBERS; i++) CloseHelper.quietCloseAll(containers[i], nodes[i]);
        CloseHelper.quietClose(clientDriver);
    }

    void send(int length) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (client.offer(buf, 0, length) < 0) {
            client.pollEgress();
            if (System.nanoTime() > deadline) throw new IllegalStateException("ingress refused");
            Thread.onSpinWait();
        }
    }

    void bid(long id, long[] b) {
        enc.bid(buf, 0, id, (int) b[0], b[1], b[2] / 100.0, b[3]);
        send(Wire.BID_LENGTH);
    }

    void open(long id, long max, long window) {
        enc.open(buf, 0, id, max, window);
        send(Wire.OPEN_LENGTH);
    }

    void await(java.util.function.BooleanSupplier done, String what) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!done.getAsBoolean()) {
            if (client != null) client.pollEgress();
            if (System.nanoTime() > deadline) throw new AssertionError("timed out: " + what + "; service errors " + errors);
            Thread.onSpinWait();
        }
    }

    int leader() {
        for (int i = 0; i < MEMBERS; i++) {
            if (containers[i] != null && nodes[i] != null
                    && nodes[i].consensusModule().context().electionStateCounter() != null
                    && roleOf(i) == Cluster.Role.LEADER) return i;
        }
        return -1;
    }

    Cluster.Role roleOf(int i) {
        return Cluster.Role.get(nodes[i].consensusModule().context().clusterNodeRoleCounter());
    }

    @Test
    void aFollowerTakesOverWithTheSameBook() throws Exception {
        Path dir = Files.createTempDirectory("difme-cluster3");
        for (int i = 0; i < MEMBERS; i++) startMember(i, dir);
        clientDriver = MediaDriver.launchEmbedded(new MediaDriver.Context().threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnStart(true).dirDeleteOnShutdown(true));
        StringBuilder ingress = new StringBuilder();
        for (int i = 0; i < MEMBERS; i++) ingress.append(i > 0 ? "," : "").append(i).append("=localhost:").append(port(i, 0));
        client = AeronCluster.connect(new AeronCluster.Context().aeronDirectoryName(clientDriver.aeronDirectoryName())
                .egressChannel("aeron:udp?endpoint=localhost:0").ingressChannel("aeron:udp").ingressEndpoints(ingress.toString())
                .egressListener((session, ts, b, offset, length, h) -> {
                    MessageHeaderDecoder hd = new MessageHeaderDecoder().wrap(b, offset);
                    if (hd.templateId() != AuctionClosedDecoder.TEMPLATE_ID) return;
                    AuctionClosedDecoder d = new AuctionClosedDecoder().wrapAndApplyHeader(b, offset, hd);
                    long id = d.auctionId();
                    d.bids();
                    for (var g : d.ranking()) ranking.add(new long[] {g.nodeRef(), g.askMinor()});
                    closedId = id;
                }));

        long[][] bids = ClusteredMatchingTest.BIDS;
        open(5, 10_000, HOUR_NS);
        for (int i = 0; i < 3; i++) bid(5, bids[i]);
        await(() -> leader() >= 0, "a leader");
        int old = leader();
        // all three bids are on every member's book before the leader goes
        for (int i = 0; i < MEMBERS; i++) {
            int m = i;
            await(() -> services[m].openAuctions() == 1, "member " + m + " has the auction");
        }
        CloseHelper.quietCloseAll(containers[old], nodes[old]);
        containers[old] = null;
        nodes[old] = null;
        await(() -> { int l = leader(); return l >= 0 && l != old; }, "a new leader");
        int fresh = leader();
        assertNotEquals(old, fresh);
        for (int i = 3; i < bids.length; i++) bid(5, bids[i]);
        // ordering barrier through the new leader's log, then the window ends
        open(6, 1, 100 * HOUR_NS);
        await(() -> services[fresh].openAuctions() == 2, "the new leader applied the late bids");
        clock.offsetMs.addAndGet(TimeUnit.HOURS.toMillis(1) + 1_000);
        await(() -> closedId == 5, "auction 5 closed by the new leader");

        BidBook b = new BidBook(bids.length);
        for (long[] x : bids) b.add((int) x[0], x[1], x[2] / 100.0, x[3]);
        int k = b.rank(10_000, W, LMAX);
        assertEquals(k, ranking.size(), "ranked");
        for (int i = 0; i < k; i++) {
            assertEquals(b.node(b.atRank(i)), ranking.get(i)[0], "node at rank " + i);
            assertEquals(b.ask(b.atRank(i)), ranking.get(i)[1], "ask at rank " + i);
        }
        assertEquals(List.of(), errors);
    }
}
