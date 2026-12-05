package dev.difme.exchange.matching;

import static org.junit.jupiter.api.Assertions.*;

import dev.difme.exchange.kernel.BidBook;
import dev.difme.exchange.kernel.Weights;
import io.aeron.Aeron;
import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.agrona.concurrent.CompositeAgent;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.ringbuffer.ManyToOneRingBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Opens and bids over a real Aeron IPC stream (embedded media driver) into the engine, as exchange-svc runs it. */
class AeronTransportTest {
    static final Weights W = new Weights(0.60, 0.25, 0.15);
    static final String CHANNEL = "aeron:ipc?term-length=64k";

    record Result(long auction, int ranked, int winnerNode) {}

    @TempDir Path dir;
    MediaDriver driver;
    Aeron aeron;
    final MatchingEngineTest.Clock clock = new MatchingEngineTest.Clock();
    final List<Result> results = new ArrayList<>();

    @BeforeEach
    void start() {
        driver = MediaDriver.launch(new MediaDriver.Context().aeronDirectoryName(dir.resolve("aeron").toString())
                .threadingMode(ThreadingMode.SHARED).dirDeleteOnStart(true).dirDeleteOnShutdown(true));
        aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
    }

    @AfterEach
    void stop() {
        aeron.close();
        driver.close();
    }

    void collect(long id, BidBook book, int ranked) {
        results.add(new Result(id, ranked, ranked == 0 ? -1 : book.node(book.atRank(0))));
    }

    /** Runs the bridge and the engine (one thread, as in exchange-svc) until {@code done} or 5 s. */
    static void runUntil(CompositeAgent agent, java.util.function.BooleanSupplier done) throws Exception {
        long end = System.nanoTime() + 5_000_000_000L;
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > end) fail("timed out");
            if (agent.doWork() == 0) Thread.onSpinWait();
        }
    }

    static void awaitConnected(AeronIntake intake) {
        long end = System.nanoTime() + 5_000_000_000L;
        while (!intake.connected()) {
            if (System.nanoTime() > end) fail("publication never connected");
            Thread.onSpinWait();
        }
    }

    @Test
    void bidsCrossAeronAndTheBestScoreWins() throws Exception {
        ManyToOneRingBuffer ring = MatchingIntake.newRing(64 * 1024);
        MatchingEngine engine = new MatchingEngine(W, 50_000, 16, 64, ring, this::collect, clock, 1000);
        Subscription sub = aeron.addSubscription(CHANNEL, 1001);
        Publication pub = aeron.addPublication(CHANNEL, 1001);
        AeronBridge bridge = new AeronBridge(sub, ring, 64);
        CompositeAgent agent = new CompositeAgent(bridge, engine);
        AeronIntake intake = new AeronIntake(pub);
        awaitConnected(intake);

        assertTrue(intake.open(7, 100_000, 50_000_000L));
        assertTrue(intake.bid(7, 10, 92_000, 80, 20_000));
        assertTrue(intake.bid(7, 11, 95_000, 98, 5_000));
        assertTrue(intake.bid(7, 12, 90_000, 60, 45_000));
        runUntil(agent, () -> engine.openAuctions() == 1 && ring.size() == 0 && sub.imageCount() > 0
                && sub.imageAtIndex(0).position() == pub.position());
        assertTrue(results.isEmpty(), "must not close before the window ends");
        clock.now += 50_000_000L;
        runUntil(agent, () -> !results.isEmpty());

        double s10 = BidBook.score(92_000, 100_000, 80, 20_000, 50_000, W);
        double s11 = BidBook.score(95_000, 100_000, 98, 5_000, 50_000, W);
        double s12 = BidBook.score(90_000, 100_000, 60, 45_000, 50_000, W);
        int expected = s10 >= s11 && s10 >= s12 ? 10 : (s11 >= s12 ? 11 : 12);
        assertEquals(new Result(7, 3, expected), results.get(0));
        assertEquals(0, bridge.malformed());
    }

    @Test
    void manyPublishingThreadsLoseNothing() throws Exception {
        ManyToOneRingBuffer ring = MatchingIntake.newRing(64 * 1024);
        MatchingEngine engine = new MatchingEngine(W, 50_000, 16, 512, ring, this::collect, clock, 1000);
        Subscription sub = aeron.addSubscription(CHANNEL, 1002);
        Publication pub = aeron.addPublication(CHANNEL, 1002);
        AeronIntake intake = new AeronIntake(pub);
        CompositeAgent agent = new CompositeAgent(new AeronBridge(sub, ring, 64), engine);
        awaitConnected(intake);
        assertTrue(intake.open(9, 1_000_000, 50_000_000L));
        runUntil(agent, () -> engine.openAuctions() == 1);

        int threads = 4, each = 100;
        List<Thread> ts = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            int base = t * each;
            ts.add(Thread.startVirtualThread(() -> {
                for (int i = 0; i < each; i++) {
                    while (!intake.bid(9, base + i, 500_000 + base + i, 90, 1_000)) Thread.onSpinWait();
                }
            }));
        }
        // keep the engine's thread going while they publish, until every published bid is in the book
        runUntil(agent, () -> ts.stream().noneMatch(Thread::isAlive) && ring.size() == 0
                && sub.imageAtIndex(0).position() == pub.position());
        clock.now += 50_000_000L;
        runUntil(agent, () -> !results.isEmpty());
        assertEquals(threads * each, results.get(0).ranked(), "every bid reached the book");
    }

    @Test
    void malformedMessagesAreSkipped() throws Exception {
        ManyToOneRingBuffer ring = MatchingIntake.newRing(64 * 1024);
        MatchingEngine engine = new MatchingEngine(W, 50_000, 16, 64, ring, this::collect, clock, 1000);
        Subscription sub = aeron.addSubscription(CHANNEL, 1003);
        Publication pub = aeron.addPublication(CHANNEL, 1003);
        AeronBridge bridge = new AeronBridge(sub, ring, 64);
        CompositeAgent agent = new CompositeAgent(bridge, engine);
        AeronIntake intake = new AeronIntake(pub);
        awaitConnected(intake);
        UnsafeBuffer junk = new UnsafeBuffer(new byte[64]);
        new Wire.Encoders().bid(junk, 0, 3, 1, 50_000, 90, 1_000);
        while (pub.offer(junk, 0, Wire.BID_LENGTH - 4) < 0) Thread.onSpinWait();   // an SBE Bid cut short
        junk.putShort(4, (short) 99);                                               // another schema's id
        while (pub.offer(junk, 0, Wire.BID_LENGTH) < 0) Thread.onSpinWait();
        assertTrue(intake.open(3, 100_000, 50_000_000L));
        assertTrue(intake.bid(3, 1, 50_000, 90, 1_000));
        runUntil(agent, () -> engine.openAuctions() == 1 && ring.size() == 0
                && sub.imageAtIndex(0).position() == pub.position());   // everything published has reached the book
        clock.now += 50_000_000L;
        runUntil(agent, () -> !results.isEmpty());
        assertEquals(2, bridge.malformed());
        assertEquals(new Result(3, 1, 1), results.get(0));
    }
}
