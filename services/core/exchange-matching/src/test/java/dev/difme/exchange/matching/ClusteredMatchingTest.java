package dev.difme.exchange.matching;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.difme.exchange.kernel.BidBook;
import dev.difme.exchange.kernel.Weights;
import dev.difme.exchange.sbe.AuctionClosedDecoder;
import dev.difme.exchange.sbe.MessageHeaderDecoder;
import dev.difme.exchange.sbe.MessageHeaderEncoder;
import dev.difme.exchange.sbe.RetuneEncoder;
import io.aeron.cluster.ClusterTool;
import io.aeron.cluster.ClusteredMediaDriver;
import io.aeron.cluster.ConsensusModule;
import io.aeron.cluster.client.AeronCluster;
import io.aeron.cluster.client.EgressListener;
import io.aeron.cluster.service.ClusterClock;
import io.aeron.cluster.service.ClusteredServiceContainer;
import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.archive.client.AeronArchive;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import java.io.File;
import java.io.PrintStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.agrona.CloseHelper;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.NoOpLock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The clustered matching engine (ADR-032 step 3) on a real single-member Aeron Cluster with its archive on disk: an
 * auction closes on cluster time and the ranking equals the kernel's; after a restart the state comes back by replaying
 * the log, and from a snapshot plus the log after it. The cluster clock is the host's time plus an offset the test
 * moves forward, so a window closes exactly when the test says without sleeping through it.
 */
class ClusteredMatchingTest {
    static final Weights W = new Weights(0.6, 0.25, 0.15);
    static final long LMAX = 50_000;
    static final long HOUR_NS = TimeUnit.HOURS.toNanos(1);

    /** Cluster time: host millis + a jump the test controls. */
    static final class JumpClock implements ClusterClock {
        final AtomicLong offsetMs = new AtomicLong();
        public long time() { return System.currentTimeMillis() + offsetMs.get(); }
        public TimeUnit timeUnit() { return TimeUnit.MILLISECONDS; }
    }

    record Closed(long auctionId, int bids, List<long[]> ranking, List<Double> scores, long seq) {}

    Path dir;
    JumpClock clock;
    ClusteredMediaDriver node;
    ClusteredServiceContainer container;
    ClusteredMatching service;
    MediaDriver clientDriver;
    AeronCluster client;
    final List<Closed> closed = new ArrayList<>();
    final List<String> bookEvents = new java.util.concurrent.CopyOnWriteArrayList<>();
    final List<String> stateEvents = new java.util.concurrent.CopyOnWriteArrayList<>();
    final List<Throwable> errors = new java.util.concurrent.CopyOnWriteArrayList<>();
    final ExpandableArrayBuffer buf = new ExpandableArrayBuffer(256);
    final Wire.Encoders enc = new Wire.Encoders();
    int port;
    Weights[] packWeights = {W};

    @BeforeEach
    void setUp() throws Exception {
        dir = Files.createTempDirectory("difme-cluster");
        clock = new JumpClock();
        port = 21000 + (int) (ProcessHandle.current().pid() % 2000) * 10;
    }

    @AfterEach
    void tearDown() {
        assertEquals(List.of(), errors, "the service threw"); // a throwing service would diverge silently between members
        stop();
        CloseHelper.quietClose(clientDriver);
    }

    void start() {
        String aeronDir = dir.resolve("aeron").toString();
        String host = "localhost";
        String members = "0," + host + ":" + port + "," + host + ":" + (port + 1) + "," + host + ":" + (port + 2) + ","
                + host + ":0," + host + ":" + (port + 4);
        MediaDriver.Context md = new MediaDriver.Context().aeronDirectoryName(aeronDir).threadingMode(ThreadingMode.SHARED)
                .termBufferSparseFile(true).dirDeleteOnStart(true).dirDeleteOnShutdown(true);
        Archive.Context archive = new Archive.Context().aeronDirectoryName(aeronDir).archiveDir(dir.resolve("archive").toFile())
                .controlChannel("aeron:udp?endpoint=" + host + ":" + (port + 4)).localControlChannel("aeron:ipc?term-length=64k")
                .replicationChannel("aeron:udp?endpoint=" + host + ":0").recordingEventsEnabled(false)
                .threadingMode(ArchiveThreadingMode.SHARED).deleteArchiveOnStart(false);
        AeronArchive.Context archiveClient = new AeronArchive.Context().lock(NoOpLock.INSTANCE)
                .controlRequestChannel(archive.localControlChannel()).controlRequestStreamId(archive.localControlStreamId())
                .controlResponseChannel(archive.localControlChannel()).aeronDirectoryName(aeronDir);
        File clusterDir = dir.resolve("cluster").toFile();
        ConsensusModule.Context cm = new ConsensusModule.Context().clusterMemberId(0).clusterMembers(members)
                .clusterDir(clusterDir).archiveContext(archiveClient.clone()).ingressChannel("aeron:udp")
                .logChannel("aeron:udp?term-length=256k|control-mode=manual|control=" + host + ":" + (port + 3))
                .replicationChannel("aeron:udp?endpoint=" + host + ":0").aeronDirectoryName(aeronDir)
                .clusterClock(clock).deleteDirOnStart(false)
                .sessionTimeoutNs(TimeUnit.DAYS.toNanos(1)); // client sessions time out on cluster time, which the test jumps
        node = ClusteredMediaDriver.launch(md, archive, cm);
        long[] caps = new long[packWeights.length];
        java.util.Arrays.fill(caps, LMAX);
        service = new ClusteredMatching(packWeights, caps, 64, 128);
        container = ClusteredServiceContainer.launch(new ClusteredServiceContainer.Context().aeronDirectoryName(aeronDir)
                .archiveContext(archiveClient.clone()).clusterDir(clusterDir).clusteredService(service)
                .errorHandler(errors::add));
        if (clientDriver == null) {
            clientDriver = MediaDriver.launchEmbedded(new MediaDriver.Context().threadingMode(ThreadingMode.SHARED)
                    .dirDeleteOnStart(true).dirDeleteOnShutdown(true));
        }
        EgressListener listener = (sessionId, ts, b, offset, length, h) -> {
            MessageHeaderDecoder hd = new MessageHeaderDecoder().wrap(b, offset);
            if (hd.templateId() == dev.difme.exchange.sbe.BookEventDecoder.TEMPLATE_ID) {
                var e = new dev.difme.exchange.sbe.BookEventDecoder().wrapAndApplyHeader(b, offset, hd);
                bookEvents.add(e.seq() + " " + switch (e.kind()) {
                    case 0 -> "fill " + e.orderId() + "<-" + e.counterOrderId() + " p" + e.counterOwner() + " @" + e.priceBps()
                            + " " + e.quantityMinor() + " left " + e.remainingMinor();
                    case 1 -> "rest " + e.orderId() + " @" + e.priceBps() + " " + e.quantityMinor();
                    case 2 -> "done " + e.orderId() + " " + dev.difme.exchange.kernel.OrderBook.Reason.values()[e.reason()];
                    default -> "reject " + e.orderId() + " " + dev.difme.exchange.kernel.OrderBook.Reject.values()[e.reason()];
                });
                return;
            }
            if (hd.templateId() == dev.difme.exchange.sbe.StateRecordDecoder.TEMPLATE_ID) {
                var st = new dev.difme.exchange.sbe.StateRecordDecoder().wrapAndApplyHeader(b, offset, hd);
                int kind = st.kind();
                String key = st.key();
                stateEvents.add(kind + "/" + key + "=" + st.body());
                return;
            }
            if (hd.templateId() != AuctionClosedDecoder.TEMPLATE_ID) return;
            AuctionClosedDecoder d = new AuctionClosedDecoder().wrapAndApplyHeader(b, offset, hd);
            List<long[]> r = new ArrayList<>();
            List<Double> sc = new ArrayList<>();
            long id = d.auctionId();
            int bids = d.bids();
            long seq = d.seq();
            for (var g : d.ranking()) {
                r.add(new long[] {g.nodeRef(), g.askMinor()});
                sc.add(g.score());
            }
            closed.add(new Closed(id, bids, r, sc, seq));
        };
        client = AeronCluster.connect(new AeronCluster.Context().egressListener(listener)
                .egressChannel("aeron:udp?endpoint=" + host + ":0").aeronDirectoryName(clientDriver.aeronDirectoryName())
                .ingressChannel("aeron:udp").ingressEndpoints("0=" + host + ":" + port));
    }

    void stop() {
        CloseHelper.quietCloseAll(client, container, node);
        client = null; container = null; node = null;
    }

    void send(int length) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (client.offer(buf, 0, length) < 0) {
            client.pollEgress();
            if (System.nanoTime() > deadline) throw new IllegalStateException("ingress refused");
            Thread.onSpinWait();
        }
    }

    void openAuction(long id, long max, long windowNanos) {
        enc.open(buf, 0, id, max, windowNanos);
        send(Wire.OPEN_LENGTH);
    }

    void bid(long id, int node, long ask, double rep, long lat) {
        enc.bid(buf, 0, id, node, ask, rep, lat);
        send(Wire.BID_LENGTH);
    }

    /** Waits until the service has applied everything sent so far (its open-auction count settles at n). */
    void awaitOpen(int n) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (service.openAuctions() != n) {
            client.pollEgress();
            if (System.nanoTime() > deadline) throw new AssertionError("open auctions " + service.openAuctions() + ", want " + n + "; " + diag());
            Thread.onSpinWait();
        }
    }

    String diag() {
        return "malformed " + service.malformed() + ", dropped " + service.dropped() + ", rejected " + service.rejected()
                + ", service errors " + errors + ", client closed " + client.isClosed();
    }

    long marker = 1_000_000;

    /** Everything sent so far has been applied: the log is ordered, so once a marker auction is open, so is all before it. */
    void barrier() {
        int n = service.openAuctions() + 1;
        openAuction(marker++, 1, 100 * HOUR_NS);
        awaitOpen(n);
    }

    Closed awaitClosed(long id) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (true) {
            client.pollEgress();
            for (Closed c : closed) if (c.auctionId() == id) return c;
            if (System.nanoTime() > deadline) throw new AssertionError("auction " + id + " did not close; " + diag());
            Thread.onSpinWait();
        }
    }

    /** What the kernel ranks for these bids: {node, ask} best first. */
    static List<long[]> expected(long max, Weights w, long[][] bids) {
        BidBook b = new BidBook(bids.length);
        for (long[] x : bids) b.add((int) x[0], x[1], x[2] / 100.0, x[3]);
        int k = b.rank(max, w, LMAX);
        List<long[]> r = new ArrayList<>();
        for (int i = 0; i < k; i++) r.add(new long[] {b.node(b.atRank(i)), b.ask(b.atRank(i))});
        return r;
    }

    static void assertRanking(List<long[]> want, Closed got) {
        assertEquals(want.size(), got.ranking().size(), "ranked");
        for (int i = 0; i < want.size(); i++) {
            assertEquals(want.get(i)[0], got.ranking().get(i)[0], "node at rank " + i);
            assertEquals(want.get(i)[1], got.ranking().get(i)[1], "ask at rank " + i);
        }
    }

    // {node, ask, reputation × 100, latency µs}; the last asks above the maximum and is not ranked
    static final long[][] BIDS = {{101, 9_000, 9000, 20_000}, {102, 8_500, 7000, 5_000}, {103, 9_500, 9900, 1_000},
            {104, 8_500, 7000, 5_000}, {105, 12_000, 9900, 1_000}};

    void sendBids(long id, int from, int to) {
        for (int i = from; i < to; i++) bid(id, (int) BIDS[i][0], BIDS[i][1], BIDS[i][2] / 100.0, BIDS[i][3]);
    }

    @Test
    void closesOnClusterTimeWithTheKernelsRanking() {
        start();
        openAuction(1, 10_000, 50_000_000L); // the PRD's 50 ms window
        sendBids(1, 0, BIDS.length);
        Closed c = awaitClosed(1);
        assertEquals(5, c.bids());
        assertRanking(expected(10_000, W, BIDS), c);
        assertEquals(BidBook.score(9_000, 10_000, 90.0, 20_000, LMAX, W), c.scores().get(
                indexOf(c, 101)), 1e-12);
        // malformed ingress and a bid for a closed auction change nothing
        buf.putLong(0, 42L);
        send(8);
        bid(1, 106, 1, 50.0, 1);
        openAuction(2, 10_000, 50_000_000L);
        assertRanking(List.of(), awaitClosed(2));
        assertEquals(1, service.malformed());
        assertEquals(1, service.dropped());
    }

    @Test
    void restartReplaysTheLog() {
        start();
        openAuction(7, 10_000, HOUR_NS);
        sendBids(7, 0, 3);
        awaitOpen(1);
        stop();
        start(); // a new service instance: no snapshot, so it rebuilds by replaying the whole log
        awaitOpen(1);
        assertFalse(service.fromSnapshot());
        sendBids(7, 3, 5);
        barrier();
        clock.offsetMs.addAndGet(TimeUnit.HOURS.toMillis(1) + 1_000);
        Closed c = awaitClosed(7);
        assertEquals(5, c.bids());
        assertRanking(expected(10_000, W, BIDS), c);
    }

    @Test
    void restartFromASnapshotAndTheLogAfterIt() {
        start();
        retune(0.5, 0.4, 0.1, 40_000);
        openAuction(8, 10_000, HOUR_NS);
        sendBids(8, 0, 2);
        awaitOpen(1);
        assertTrue(ClusterTool.snapshot(dir.resolve("cluster").toFile(), new PrintStream(OutputStream.nullOutputStream())), "snapshot");
        // after the snapshot: one more bid and a second auction, both only in the log
        sendBids(8, 2, 3);
        openAuction(9, 10_000, 2 * HOUR_NS);
        bid(9, 201, 7_000, 80.0, 1_000);
        awaitOpen(2);
        stop();
        start();
        awaitOpen(2);
        assertTrue(service.fromSnapshot(), "started from the snapshot");
        sendBids(8, 3, 5);
        barrier();
        clock.offsetMs.addAndGet(TimeUnit.HOURS.toMillis(1) + 1_000);
        Closed c = awaitClosed(8);
        assertEquals(5, c.bids());
        Weights retuned = new Weights(0.5, 0.4, 0.1);
        List<long[]> want = expectedWithCap(10_000, retuned, 40_000, BIDS);
        assertRanking(want, c);
        clock.offsetMs.addAndGet(TimeUnit.HOURS.toMillis(1));
        Closed c9 = awaitClosed(9);
        assertEquals(1, c9.bids());
        assertEquals(201, c9.ranking().get(0)[0]);
    }

    /**
     * exchange-svc's side: one client with a shared (non-exclusive) ingress, an intake per pack used by four threads at
     * once, and the egress agent delivering each close with its pack. Pack 1 has other weights, and ranks with them.
     */
    @Test
    void intakesPerPackAndTheEgressAgent() throws Exception {
        Weights w1 = new Weights(0.2, 0.7, 0.1);
        packWeights = new Weights[] {W, w1};
        start();
        java.util.Map<Long, long[][]> got = new java.util.concurrent.ConcurrentHashMap<>();
        java.util.Map<Long, Integer> packOf = new java.util.concurrent.ConcurrentHashMap<>();
        ClusterEgress egress = new ClusterEgress((pack, id, r) -> {
            long[][] x = new long[r.ranked()][];
            for (int i = 0; i < r.ranked(); i++) x[i] = new long[] {r.node(i), r.ask(i)};
            got.put(id, x);
            packOf.put(id, pack);
        }, new org.agrona.concurrent.SystemEpochClock());
        AeronCluster shared = AeronCluster.connect(new AeronCluster.Context().egressListener(egress).isIngressExclusive(false)
                .egressChannel("aeron:udp?endpoint=localhost:0").aeronDirectoryName(clientDriver.aeronDirectoryName())
                .ingressChannel("aeron:udp").ingressEndpoints("0=localhost:" + port));
        egress.attach(shared);
        org.agrona.concurrent.AgentRunner runner = new org.agrona.concurrent.AgentRunner(
                new org.agrona.concurrent.SleepingMillisIdleStrategy(1), errors::add, null, egress);
        org.agrona.concurrent.AgentRunner.startOnThread(runner);
        try {
            ClusterIntake pack0 = new ClusterIntake(shared, 0), pack1 = new ClusterIntake(shared, 1);
            while (!pack0.open(20, 1_000_000, HOUR_NS)) Thread.onSpinWait();
            while (!pack1.open(21, 1_000_000, HOUR_NS)) Thread.onSpinWait();
            long[][] bids = new long[100][];
            java.util.Random rnd = new java.util.Random(7);
            for (int i = 0; i < bids.length; i++) bids[i] = new long[] {1000 + i, 500_000 + rnd.nextInt(600_000), rnd.nextInt(10_001), rnd.nextInt(60_000)};
            Thread[] threads = new Thread[4];
            for (int t = 0; t < threads.length; t++) {
                int from = t * 25;
                threads[t] = new Thread(() -> {
                    for (int i = from; i < from + 25; i++) {
                        long[] b = bids[i];
                        while (!pack0.bid(20, (int) b[0], b[1], b[2] / 100.0, b[3])) Thread.onSpinWait();
                        while (!pack1.bid(21, (int) b[0], b[1], b[2] / 100.0, b[3])) Thread.onSpinWait();
                    }
                });
                threads[t].start();
            }
            for (Thread t : threads) t.join();
            while (!pack0.open(marker++, 1, 100 * HOUR_NS)) Thread.onSpinWait(); // ordering barrier
            awaitOpen(3);
            clock.offsetMs.addAndGet(TimeUnit.HOURS.toMillis(1) + 1_000);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!(got.containsKey(20L) && got.containsKey(21L))) {
                if (System.nanoTime() > deadline) throw new AssertionError("closes not delivered: " + got.keySet() + "; " + diag());
                Thread.sleep(5);
            }
            assertEquals(0, packOf.get(20L));
            assertEquals(1, packOf.get(21L));
            // the threads interleaved, so the arrival order (the last tie-break) is the log's; asks are distinct
            // enough here that it never decides, and the kernel's ranking over the same bids is the reference
            for (long id : new long[] {20, 21}) {
                Weights w = id == 20 ? W : w1;
                List<long[]> want = expectedWithCap(1_000_000, w, LMAX, bids);
                long[][] g = got.get(id);
                assertEquals(want.size(), g.length, "ranked in " + id);
                for (int i = 0; i < g.length; i++) {
                    assertEquals(want.get(i)[0], g[i][0], id + " node at rank " + i);
                }
            }
        } finally {
            runner.close();
            shared.close();
        }
    }

    /**
     * ADR-033 L2: closes are numbered; CatchUp resends the retained closes after a sequence to the asking session only,
     * changes nothing, and the retained closes and the sequence survive a snapshot and restart.
     */
    @Test
    void catchUpResendsRetainedClosesAcrossASnapshot() {
        start();
        openAuction(31, 10_000, 50_000_000L);
        sendBids(31, 0, 2);
        Closed a = awaitClosed(31);
        openAuction(32, 10_000, 50_000_000L);
        sendBids(32, 2, 4);
        Closed b = awaitClosed(32);
        assertEquals(1, a.seq());
        assertEquals(2, b.seq());
        catchUp(1);
        awaitCopies(32, 2);
        assertEquals(1, closed.stream().filter(c -> c.auctionId() == 31).count(), "nothing at or before afterSeq");
        Closed again = closed.get(closed.size() - 1);
        assertEquals(2, again.seq());
        assertEquals(b.bids(), again.bids());
        assertRanking(b.ranking(), again);
        assertTrue(ClusterTool.snapshot(dir.resolve("cluster").toFile(), new PrintStream(OutputStream.nullOutputStream())), "snapshot");
        stop();
        closed.clear();
        start();
        barrier();
        assertTrue(service.fromSnapshot());
        assertEquals(2, service.closeSeq(), "the sequence survives the snapshot");
        catchUp(0);
        awaitCopies(31, 1);
        awaitCopies(32, 1);
        openAuction(33, 10_000, 50_000_000L);
        assertEquals(3, awaitClosed(33).seq());
    }

    void place(int pack, long orderId, int side, int owner, int bps, long qty, long ticket, boolean ioc) {
        enc.place(buf, 0, pack, orderId, side, owner, bps, qty, ticket, ioc);
        send(Wire.PLACE_LENGTH);
    }

    void awaitBookEvents(int n) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (bookEvents.size() < n) {
            client.pollEgress();
            if (System.nanoTime() > deadline) throw new AssertionError(n + " book events, got " + bookEvents + "; " + diag());
            Thread.onSpinWait();
        }
    }

    /**
     * CLOB (ADR-018) through the log: offers rest, an intent takes the cheapest that can fund it whole, a cancel removes
     * one; the events share the close sequence; resting orders survive a snapshot and restart with their priorities;
     * CatchUp resends a missed fill.
     */
    @Test
    void orderBookTradesThroughTheLogAndSurvivesASnapshot() {
        start();
        place(0, 1, 0, 71, 450, 10_000_000, 0, false);
        place(0, 2, 0, 72, 400, 5_000_000, 0, false);
        place(0, 3, 0, 73, 400, 20_000_000, 0, false);
        place(0, 10, 1, 900, 500, 8_000_000, 0, true);
        enc.cancel(buf, 0, 0, 1);
        send(Wire.CANCEL_LENGTH);
        awaitBookEvents(6);
        assertEquals(List.of("1 rest 1 @450 10000000", "2 rest 2 @400 5000000", "3 rest 3 @400 20000000",
                "4 fill 10<-3 p73 @400 8000000 left 12000000", "5 done 10 FILLED", "6 done 1 CANCELLED"), bookEvents);
        bookEvents.clear();
        place(0, 4, 0, 74, 9_999, 1_000, 0, false);
        awaitBookEvents(1);
        assertEquals(List.of("7 rest 4 @9999 1000"), bookEvents);
        assertTrue(ClusterTool.snapshot(dir.resolve("cluster").toFile(), new PrintStream(OutputStream.nullOutputStream())), "snapshot");
        place(0, 5, 0, 75, 390, 1_000_000, 500_000, false);       // after the snapshot: only in the log
        awaitBookEvents(2);
        stop();
        bookEvents.clear();
        start();
        barrier();
        assertTrue(service.fromSnapshot());
        assertEquals(8, service.closeSeq(), "the sequence survives the snapshot and replay");
        assertEquals(5_000_000, service.book(0).remaining(2));
        assertEquals(12_000_000, service.book(0).remaining(3));
        assertEquals(1_000_000, service.book(0).remaining(5));
        assertEquals(-1, service.book(0).remaining(1));
        // 4,000,000 is over 75's ticket; 72 and 73 are both at 4.00% and 72 came first
        place(0, 11, 1, 901, 450, 4_000_000, 0, true);
        awaitBookEvents(2);
        assertEquals(List.of("9 fill 11<-2 p72 @400 4000000 left 1000000", "10 done 11 FILLED"), bookEvents);
        bookEvents.clear();
        catchUp(8);                                                // a client that missed the fill gets it again
        awaitBookEvents(2);
        assertEquals(List.of("9 fill 11<-2 p72 @400 4000000 left 1000000", "10 done 11 FILLED"), bookEvents);
    }

    void state(int kind, String key, String body) {
        send(enc.state(buf, 0, kind, key, body));
    }

    void awaitStates(int n) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (stateEvents.size() < n) {
            client.pollEgress();
            if (System.nanoTime() > deadline) throw new AssertionError(n + " state records, got " + stateEvents + "; " + diag());
            Thread.onSpinWait();
        }
    }

    /**
     * ADR-033 L2: mandates and settings as state records in the log. Each is echoed to every session; the engine keeps
     * the newest per key, in its snapshot too, and a CatchUp gets them all (a restarted or new view rebuilds from them).
     */
    @Test
    void stateRecordsAreKeptNewestPerKeyAndResentOnCatchUp() {
        start();
        state(1, "17", "{\"budget\":100}");
        state(2, "fr01-buy", "{\"windowMs\":50}");
        state(1, "17", "{\"budget\":60}");
        awaitStates(3);
        assertEquals(List.of("1/17={\"budget\":100}", "2/fr01-buy={\"windowMs\":50}", "1/17={\"budget\":60}"), stateEvents);
        assertEquals(2, service.stateRecords());
        buf.putInt(0, 0);                                           // a state record whose lengths do not add up
        enc.state(buf, 0, 1, "x", "{}");
        send(Wire.HEADER + 1);
        barrier();
        assertEquals(1, service.malformed());
        assertTrue(ClusterTool.snapshot(dir.resolve("cluster").toFile(), new PrintStream(OutputStream.nullOutputStream())), "snapshot");
        state(1, "18", "{\"budget\":5}");                          // only in the log after the snapshot
        awaitStates(4);
        stop();
        stateEvents.clear();
        start();
        barrier();
        assertTrue(service.fromSnapshot());
        assertEquals(3, service.stateRecords());
        catchUp(0);
        awaitStates(3);
        assertEquals(List.of("2/fr01-buy={\"windowMs\":50}", "1/17={\"budget\":60}", "1/18={\"budget\":5}"), stateEvents);
    }

    void catchUp(long after) {
        new dev.difme.exchange.sbe.CatchUpEncoder().wrapAndApplyHeader(buf, 0, new MessageHeaderEncoder()).afterSeq(after);
        send(Wire.CATCH_UP_LENGTH);
    }

    void awaitCopies(long id, int n) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (closed.stream().filter(c -> c.auctionId() == id).count() < n) {
            client.pollEgress();
            if (System.nanoTime() > deadline) throw new AssertionError(n + " copies of close " + id + " not received; " + diag());
            Thread.onSpinWait();
        }
    }

    /**
     * ADR-033 tier 4: the log projector replays the cluster's archived log into the database (every input and close
     * timer by log position) and the egress feeds the closes with their ranking (by close sequence); a second projector
     * started on the same tables writes nothing twice and continues with what is new.
     */
    @Test
    void projectsTheLogAndTheClosesIntoTheDatabase() throws Exception {
        start();
        retune(0.5, 0.3, 0.2, 40_000);
        openAuction(41, 10_000, 50_000_000L);
        sendBids(41, 0, 3);
        Closed c = awaitClosed(41);
        String url = "jdbc:h2:mem:projection" + port + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
        try (AeronArchive archive = AeronArchive.connect(new AeronArchive.Context().aeronDirectoryName(clientDriver.aeronDirectoryName())
                     .controlRequestChannel("aeron:udp?endpoint=localhost:" + (port + 4))
                     .controlResponseChannel("aeron:udp?endpoint=localhost:0"));
             io.aeron.Aeron aeron = io.aeron.Aeron.connect(new io.aeron.Aeron.Context().aeronDirectoryName(clientDriver.aeronDirectoryName()))) {
            JdbcProjection rows = new JdbcProjection(url, "sa", "", 64);
            LogProjector p = new LogProjector(archive, aeron, rows, "aeron:udp?endpoint=localhost:" + (port + 5), 1001);
            awaitRows(p, url, "SELECT COUNT(*) FROM exchange_log", 6); // retune, open, 3 bids, the close timer
            assertEquals(List.of("retune", "open", "bid", "bid", "bid", "close"), strings(url, "SELECT kind FROM exchange_log ORDER BY position"));
            assertEquals(List.of("101", "102", "103"), strings(url, "SELECT node_ref FROM exchange_log WHERE kind = 'bid' ORDER BY position"));
            p.onClose();
            rows.close();

            // the closes from the egress, by sequence: a fresh client asks CatchUp from what the table holds (0)
            JdbcProjection closes = new JdbcProjection(url, "sa", "", 64);
            ClusterEgress egress = new ClusterEgress(new ClusterEgress.Sink() {
                public void onClosed(int pack, long id, Ranking r) { }
                public void onClosed(int pack, long id, Ranking r, long seq, long at, int bids) { closes.closed(seq, id, pack, at, bids, r); }
            }, new org.agrona.concurrent.SystemEpochClock());
            AeronCluster other = AeronCluster.connect(new AeronCluster.Context().egressListener(egress).isIngressExclusive(false)
                    .egressChannel("aeron:udp?endpoint=localhost:0").aeronDirectoryName(clientDriver.aeronDirectoryName())
                    .ingressChannel("aeron:udp").ingressEndpoints("0=localhost:" + port));
            egress.attach(other);
            egress.requestCatchUp(closes.lastSeq());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (closes.lastSeq() < c.seq()) {
                egress.doWork();
                client.pollEgress();
                if (System.nanoTime() > deadline) throw new AssertionError("close not projected; " + diag());
                Thread.onSpinWait();
            }
            closes.close();
            other.close();
            assertEquals(List.of(String.valueOf(c.ranking().get(0)[0])),
                    strings(url, "SELECT node_ref FROM exchange_close_rank r JOIN exchange_close c ON c.seq = r.seq WHERE c.auction_id = 41 AND r.rank_no = 0"));
            assertEquals(List.of("3"), strings(url, "SELECT bids FROM exchange_close WHERE auction_id = 41"));

            // restart: positions come from the table; only the new auction is written
            openAuction(42, 10_000, HOUR_NS);
            bid(42, 301, 9_000, 90.0, 1_000);
            JdbcProjection again = new JdbcProjection(url, "sa", "", 64);
            LogProjector p2 = new LogProjector(archive, aeron, again, "aeron:udp?endpoint=localhost:" + (port + 6), 1002);
            awaitRows(p2, url, "SELECT COUNT(*) FROM exchange_log", 8);
            assertEquals(List.of("2"), strings(url, "SELECT COUNT(*) FROM exchange_log WHERE auction_id = 42"));
            assertEquals(List.of("6"), strings(url, "SELECT COUNT(*) FROM exchange_log WHERE position <= " + rowsBefore(url, 42)));
            p2.onClose();
            again.close();
        }
    }

    /**
     * ADR-018: while a member elects or restarts its log recording is stopped. A projector that has everything waits for
     * the member to go on, without asking the archive for a replay it refuses, and takes what follows.
     */
    @Test
    void aProjectorAtTheEndOfAStoppedLogWaitsForTheMemberToGoOn() throws Exception {
        start();
        String channel = "aeron:udp?term-length=64k|endpoint=localhost:" + (port + 7);
        try (AeronArchive archive = AeronArchive.connect(new AeronArchive.Context().aeronDirectoryName(clientDriver.aeronDirectoryName())
                     .controlRequestChannel("aeron:udp?endpoint=localhost:" + (port + 4))
                     .controlResponseChannel("aeron:udp?endpoint=localhost:0"));
             io.aeron.Aeron aeron = io.aeron.Aeron.connect(new io.aeron.Aeron.Context().aeronDirectoryName(clientDriver.aeronDirectoryName()))) {
            long clusterLog = LogProjector.logRecording(archive);
            // a newer log recording, stopped after one close timer
            archive.startRecording(channel, LogProjector.LOG_STREAM_ID, io.aeron.archive.codecs.SourceLocation.REMOTE, true);
            long end;
            int session, firstTerm;
            try (io.aeron.ExclusivePublication log = aeron.addExclusivePublication(channel, LogProjector.LOG_STREAM_ID)) {
                session = log.sessionId();
                firstTerm = log.initialTermId();
                end = timer(log, 71);
                awaitRecorded(archive, clusterLog, end, false);
            }
            long recording = awaitRecorded(archive, clusterLog, end, true);

            List<Long> closed = new ArrayList<>();
            long[] stored = {end};
            LogProjector p = new LogProjector(archive, aeron, new LogProjector.Sink() {
                public void open(long at, long time, long id, int pack, long max, long window) { }
                public void bid(long at, long time, long id, int node, long ask, double reputation, long latency) { }
                public void retune(long at, long time, int pack, double price, double reputation, double latency, long max) { }
                public void closeTimer(long at, long time, long id) { closed.add(id); stored[0] = at; }
                public void flush() { }
                public long lastPosition() { return stored[0]; }
            }, "aeron:udp?endpoint=localhost:" + (port + 8), 1003);
            for (long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2_500); System.nanoTime() < until; Thread.sleep(5)) p.doWork();
            assertEquals(List.of(), closed);

            String more = new io.aeron.ChannelUriStringBuilder(channel).sessionId(session).initialPosition(end, firstTerm, 64 * 1024).build();
            archive.extendRecording(recording, more, LogProjector.LOG_STREAM_ID, io.aeron.archive.codecs.SourceLocation.REMOTE, true);
            try (io.aeron.ExclusivePublication log = aeron.addExclusivePublication(more, LogProjector.LOG_STREAM_ID)) {
                timer(log, 72);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                while (closed.isEmpty()) {
                    p.doWork();
                    if (System.nanoTime() > deadline) throw new AssertionError("nothing after the log went on; " + diag());
                    Thread.sleep(2);
                }
            }
            assertEquals(List.of(72L), closed);
            p.onClose();
        }
    }

    /** Writes a close timer as the consensus module does; returns its end position. */
    private static long timer(io.aeron.ExclusivePublication log, long auction) throws InterruptedException {
        var buffer = new org.agrona.concurrent.UnsafeBuffer(new byte[128]);
        var timer = new io.aeron.cluster.codecs.TimerEventEncoder();
        timer.wrapAndApplyHeader(buffer, 0, new io.aeron.cluster.codecs.MessageHeaderEncoder()).leadershipTermId(0).correlationId(auction).timestamp(1);
        int length = io.aeron.cluster.codecs.MessageHeaderEncoder.ENCODED_LENGTH + timer.encodedLength();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20), end;
        while ((end = log.offer(buffer, 0, length)) < 0) {
            if (System.nanoTime() > deadline) throw new AssertionError("log publication: " + end);
            Thread.sleep(2);
        }
        return end;
    }

    /** Cluster run 31: a projector whose archive client was closed asked it again every second, for ever. */
    @Test
    void aProjectorWithoutItsArchiveStops() {
        start();
        int[] stops = {0};
        try (AeronArchive archive = AeronArchive.connect(new AeronArchive.Context().aeronDirectoryName(clientDriver.aeronDirectoryName())
                .controlRequestChannel("aeron:udp?endpoint=localhost:" + (port + 4))
                .controlResponseChannel("aeron:udp?endpoint=localhost:0"))) {
            var onError = ProjectorMain.stopWithoutArchive(archive, () -> stops[0]++);
            onError.onError(new IllegalStateException("anything else"));
            assertEquals(0, stops[0], "the archive still answers");
            archive.close();
            onError.onError(org.junit.jupiter.api.Assertions.assertThrows(io.aeron.archive.client.ArchiveException.class,
                    () -> LogProjector.logRecording(archive)));
            assertEquals(1, stops[0]);
        }
    }

    /** Waits until a recording newer than {@code after} holds the log up to {@code position} (and has stopped). */
    private static long awaitRecorded(AeronArchive archive, long after, long position, boolean stopped) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (true) {
            long id = LogProjector.logRecording(archive);
            if (id > after && (stopped ? archive.getStopPosition(id) == position : archive.getRecordingPosition(id) >= position)) return id;
            if (System.nanoTime() > deadline) throw new AssertionError("recording " + id + " not at " + position);
            Thread.sleep(5);
        }
    }

    void awaitRows(LogProjector p, String url, String sql, int n) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (Integer.parseInt(strings(url, sql).get(0)) < n) {
            p.doWork();
            if (System.nanoTime() > deadline) throw new AssertionError(sql + " < " + n + ": " + strings(url, sql) + ", applied " + p.applied()
                    + ", skipped " + p.skipped() + ", failures " + p.failures());
            Thread.sleep(2);
        }
        Thread.sleep(200);
        p.doWork();
        assertEquals(List.of(String.valueOf(n)), strings(url, sql), "no more rows than expected");
    }

    static long rowsBefore(String url, long auction) throws Exception {
        return Long.parseLong(strings(url, "SELECT MIN(position) FROM exchange_log WHERE auction_id = " + auction).get(0)) - 1;
    }

    static List<String> strings(String url, String sql) throws Exception {
        try (var conn = java.sql.DriverManager.getConnection(url, "sa", ""); var st = conn.createStatement(); var r = st.executeQuery(sql)) {
            List<String> out = new ArrayList<>();
            while (r.next()) out.add(r.getString(1));
            return out;
        }
    }

    /**
     * ADR-018: a client whose session is gone is replaced by its connection, after the backoff and not before, request
     * threads are refused in between, and the new session asks for the close it missed while it was away.
     */
    @Test
    void aLostSessionIsReplacedAndCatchesUpOnWhatItMissed() {
        start();
        List<Long> got = new java.util.concurrent.CopyOnWriteArrayList<>();
        List<String> said = new java.util.concurrent.CopyOnWriteArrayList<>();
        AtomicLong now = new AtomicLong();
        ClusterEgress egress = new ClusterEgress((pack, id, r) -> got.add(id), now::get);
        ClusterConnection connection = ClusterConnection.reconnecting(() -> new AeronCluster.Context().egressListener(egress)
                .isIngressExclusive(false).egressChannel("aeron:udp?endpoint=localhost:0")
                .aeronDirectoryName(clientDriver.aeronDirectoryName()).ingressChannel("aeron:udp")
                .ingressEndpoints("0=localhost:" + port), now::get, said::add);
        egress.attach(connection);
        java.util.concurrent.atomic.AtomicBoolean drop = new java.util.concurrent.atomic.AtomicBoolean();
        org.agrona.concurrent.Agent agent = new org.agrona.concurrent.Agent() {
            public int doWork() {
                // the session ends on the agent's own thread, as a closed session does inside pollEgress
                if (drop.compareAndSet(true, false)) connection.current().close();
                return egress.doWork();
            }
            public String roleName() { return "test-egress"; }
        };
        org.agrona.concurrent.AgentRunner runner = new org.agrona.concurrent.AgentRunner(
                new org.agrona.concurrent.SleepingMillisIdleStrategy(1), errors::add, null, agent);
        org.agrona.concurrent.AgentRunner.startOnThread(runner);
        try {
            ClusterIntake intake = new ClusterIntake(connection, 0);
            awaitTrue(() -> intake.open(41, 10_000, 50_000_000L), "first session");
            awaitTrue(() -> intake.bid(41, 101, 9_000, 0.9, 20_000), "bid");
            awaitTrue(() -> got.contains(41L), "close of 41");
            AeronCluster first = connection.current();
            drop.set(true);
            awaitTrue(() -> first.isClosed() && connection.current() == null, "session dropped");
            assertFalse(intake.open(43, 10_000, HOUR_NS), "no session: refused, the caller sheds");
            openAuction(42, 10_000, 50_000_000L);       // through another client, while this one is away
            sendBids(42, 0, 2);
            awaitClosed(42);
            assertFalse(got.contains(42L));
            assertEquals(1, connection.sessions(), "no reconnect before the backoff");
            now.addAndGet(ClusterConnection.MIN_BACKOFF_MS);
            awaitTrue(() -> got.contains(42L), "close of 42 by CatchUp on the new session");
            assertEquals(2, connection.sessions());
            assertTrue(connection.current() != first && !connection.current().isClosed());
            assertTrue(egress.catchUps() >= 1);
            assertTrue(said.stream().anyMatch(m -> m.startsWith("cluster session lost")), said.toString());
        } finally {
            runner.close();
            connection.close();
        }
    }

    static void awaitTrue(java.util.function.BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError(what + ": not within 20 s");
            Thread.onSpinWait();
        }
    }

    /** The client side: a gap in the close sequence is counted and answered with a CatchUp from the last seen. */
    @Test
    void egressCountsGapsInTheCloseSequence() {
        List<Long> got = new ArrayList<>();
        ClusterEgress e = new ClusterEgress((pack, id, r) -> got.add(id), () -> 0L);
        ExpandableArrayBuffer b = new ExpandableArrayBuffer(128);
        for (long seq : new long[] {1, 2, 5, 3}) {
            var enc = new dev.difme.exchange.sbe.AuctionClosedEncoder().wrapAndApplyHeader(b, 0, new MessageHeaderEncoder())
                    .auctionId(100 + seq).closedAt(1).bids(0).pack(0).seq(seq);
            enc.rankingCount(0);
            e.onMessage(1, 0, b, 0, MessageHeaderEncoder.ENCODED_LENGTH + enc.encodedLength(), null);
        }
        assertEquals(List.of(101L, 102L, 105L, 103L), got, "every close reaches the sink; the sink dedupes");
        assertEquals(1, e.gaps());
        assertEquals(5, e.lastSeq());
    }

    void retune(double p, double r, double l, long cap) {
        new RetuneEncoder().wrapAndApplyHeader(buf, 0, new MessageHeaderEncoder()).price(p).reputation(r).latency(l).latencyMaxMicros(cap).pack(0);
        send(MessageHeaderEncoder.ENCODED_LENGTH + RetuneEncoder.BLOCK_LENGTH);
    }

    static List<long[]> expectedWithCap(long max, Weights w, long cap, long[][] bids) {
        BidBook b = new BidBook(bids.length);
        for (long[] x : bids) b.add((int) x[0], x[1], x[2] / 100.0, x[3]);
        int k = b.rank(max, w, cap);
        List<long[]> r = new ArrayList<>();
        for (int i = 0; i < k; i++) r.add(new long[] {b.node(b.atRank(i)), b.ask(b.atRank(i))});
        return r;
    }

    static int indexOf(Closed c, long node) {
        for (int i = 0; i < c.ranking().size(); i++) if (c.ranking().get(i)[0] == node) return i;
        throw new AssertionError("node " + node + " not ranked");
    }
}
