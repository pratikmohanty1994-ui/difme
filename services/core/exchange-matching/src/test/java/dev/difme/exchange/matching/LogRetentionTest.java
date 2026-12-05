package dev.difme.exchange.matching;

import static org.junit.jupiter.api.Assertions.*;

import dev.difme.exchange.kernel.Weights;
import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.archive.client.AeronArchive;
import io.aeron.cluster.ClusterTool;
import io.aeron.cluster.ClusteredMediaDriver;
import io.aeron.cluster.ConsensusModule;
import io.aeron.cluster.RecordingLog;
import io.aeron.cluster.client.AeronCluster;
import io.aeron.cluster.service.ClusteredServiceContainer;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import java.io.File;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.agrona.CloseHelper;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.NoOpLock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * ADR-033 log retention: after two snapshots the log before the older one is purged from the archive, and the member
 * still recovers its book (newest snapshot + the log after it) from what is left.
 */
class LogRetentionTest {
    static final int TERM = 64 * 1024, SEGMENT = 128 * 1024, OPEN = 10;
    final int base = 26000 + (int) (ProcessHandle.current().pid() % 1000) * 10;
    final ExpandableArrayBuffer buf = new ExpandableArrayBuffer(128);
    final Wire.Encoders enc = new Wire.Encoders();
    Path dir;
    String aeronDir;
    ClusteredMediaDriver node;
    ClusteredServiceContainer container;
    ClusteredMatching service;
    MediaDriver clientDriver;
    AeronCluster client;
    AeronArchive.Context archiveClient;
    final java.util.List<Throwable> errors = new java.util.concurrent.CopyOnWriteArrayList<>();

    void start() {
        aeronDir = dir.resolve("aeron").toString();
        MediaDriver.Context md = new MediaDriver.Context().aeronDirectoryName(aeronDir).threadingMode(ThreadingMode.SHARED)
                .termBufferSparseFile(true).dirDeleteOnStart(true).dirDeleteOnShutdown(true);
        Archive.Context archive = new Archive.Context().aeronDirectoryName(aeronDir).archiveDir(dir.resolve("archive").toFile())
                .controlChannel("aeron:udp?endpoint=localhost:" + (base + 4)).localControlChannel("aeron:ipc?term-length=64k")
                .replicationChannel("aeron:udp?endpoint=localhost:0").recordingEventsEnabled(false).segmentFileLength(SEGMENT)
                .threadingMode(ArchiveThreadingMode.SHARED).archiveId(0);
        archiveClient = new AeronArchive.Context().lock(NoOpLock.INSTANCE)
                .controlRequestChannel(archive.localControlChannel()).controlRequestStreamId(archive.localControlStreamId())
                .controlResponseChannel(archive.localControlChannel()).aeronDirectoryName(aeronDir);
        String members = "0,localhost:" + base + ",localhost:" + (base + 1) + ",localhost:" + (base + 2) + ",localhost:0,localhost:" + (base + 4);
        ConsensusModule.Context cm = new ConsensusModule.Context().clusterMemberId(0).clusterMembers(members)
                .clusterDir(dir.resolve("cluster").toFile()).archiveContext(archiveClient.clone()).ingressChannel("aeron:udp")
                .logChannel("aeron:udp?term-length=" + TERM).replicationChannel("aeron:udp?endpoint=localhost:0").aeronDirectoryName(aeronDir).errorHandler(errors::add);
        node = ClusteredMediaDriver.launch(md, archive, cm);
        service = new ClusteredMatching(new Weights(0.4, 0.3, 0.3), 50_000, 64, 16);
        container = ClusteredServiceContainer.launch(new ClusteredServiceContainer.Context().aeronDirectoryName(aeronDir)
                .archiveContext(archiveClient.clone()).clusterDir(dir.resolve("cluster").toFile()).clusteredService(service).errorHandler(errors::add));
        clientDriver = MediaDriver.launchEmbedded(new MediaDriver.Context().threadingMode(ThreadingMode.SHARED).dirDeleteOnShutdown(true));
        client = AeronCluster.connect(new AeronCluster.Context().aeronDirectoryName(clientDriver.aeronDirectoryName())
                .ingressChannel("aeron:udp").ingressEndpoints("0=localhost:" + base).egressChannel("aeron:udp?endpoint=localhost:0").egressListener((sessionId, timestamp, b, offset, length, header) -> {}));
    }

    void stop() {
        CloseHelper.quietCloseAll(client, container, node, clientDriver);
        client = null;
    }

    @AfterEach
    void tearDown() {
        stop();
    }

    void send(int length) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (client.offer(buf, 0, length) < 0) {
            client.pollEgress();
            if (System.nanoTime() > deadline) throw new IllegalStateException("ingress refused");
            Thread.onSpinWait();
        }
    }

    /** Log filler: bids for an auction that does not exist (logged, then dropped by the engine). */
    void fill(int n) {
        for (int i = 0; i < n; i++) {
            enc.bid(buf, 0, 999_999, i % 100, 1_000, 0.5, 100);
            send(Wire.BID_LENGTH);
        }
    }

    void await(java.util.function.BooleanSupplier done, String what) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!done.getAsBoolean()) {
            if (client != null) client.pollEgress();
            if (System.nanoTime() > deadline) throw new AssertionError("timed out: " + what + " (fromSnapshot " + service.fromSnapshot() + ", open " + service.openAuctions() + ", errors " + errors + ")");
            Thread.onSpinWait();
        }
    }

    long logStart() {
        try (AeronArchive a = AeronArchive.connect(archiveClient.clone());
             RecordingLog log = new RecordingLog(dir.resolve("cluster").toFile(), false)) {
            return a.getStartPosition(log.findLastTermRecordingId());
        }
    }

    long purge(int keep) {
        try (AeronArchive a = AeronArchive.connect(archiveClient.clone())) {
            return LogRetention.purge(dir.resolve("cluster").toFile(), a, keep);
        }
    }

    @Test
    void purgesBeforeTheOlderSnapshotAndStillRecovers() throws Exception {
        dir = Files.createTempDirectory("difme-retention");
        start();
        for (int id = 1; id <= OPEN; id++) {
            enc.open(buf, 0, id, 1_000, TimeUnit.HOURS.toNanos(1));
            send(Wire.OPEN_LENGTH);
        }
        await(() -> service.openAuctions() == OPEN, "auctions open");
        File clusterDir = dir.resolve("cluster").toFile();
        PrintStream quiet = new PrintStream(OutputStream.nullOutputStream());
        assertEquals(-1, purge(2), "nothing to purge before any snapshot");
        fill(6_000);
        await(() -> service.dropped() >= 6_000, "first fill applied");
        assertTrue(ClusterTool.snapshot(clusterDir, quiet), "first snapshot");
        fill(6_000);
        await(() -> service.dropped() >= 12_000, "second fill applied");
        assertTrue(ClusterTool.snapshot(clusterDir, quiet), "second snapshot");
        fill(500);
        await(() -> service.dropped() >= 12_500, "tail applied");

        assertEquals(0, logStart());
        long kept2 = purge(2);
        assertTrue(kept2 > 0 && kept2 % SEGMENT == 0, "segments before the older snapshot purged: " + kept2);
        assertEquals(kept2, logStart());
        long kept1 = purge(1);
        assertTrue(kept1 > kept2, "keeping one snapshot purges further: " + kept1 + " vs " + kept2);
        assertEquals(-1, purge(1), "idempotent");

        stop();
        start();
        await(() -> service.fromSnapshot() && service.openAuctions() == OPEN, "recovered from the snapshot");
        fill(10);   // and takes new messages
        await(() -> service.dropped() >= 10, "accepts after recovery");
    }
}
