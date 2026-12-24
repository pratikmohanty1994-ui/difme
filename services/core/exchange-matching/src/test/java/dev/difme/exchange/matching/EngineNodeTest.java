package dev.difme.exchange.matching;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EngineNodeTest {
    /**
     * Seen on the cluster (2026-12-24): a stall closed the archive's client, the archive ended, and the member stayed up,
     * ready and useless. Its process has to hear of it.
     */
    @Test
    void aMemberWhoseArchiveEndsSaysSo(@TempDir Path dir) throws InterruptedException {
        var ended = new LinkedBlockingQueue<String>();
        try (EngineNode n = EngineNode.launch(new EngineNode.Config(0, List.of("localhost"), dir, 1, 16, 16, 4_000), ended::add)) {
            assertNull(ended.poll(1, TimeUnit.SECONDS), "a healthy member goes on");
            n.archive().context().aeron().close();                 // what Aeron does after a stall
            assertNotNull(ended.poll(20, TimeUnit.SECONDS));
        }
    }

    @Test
    void aMemberWaitsForItsOwnName() throws InterruptedException {
        assertTrue(EngineNode.awaitOwnName("localhost", 1_000));
        assertFalse(EngineNode.awaitOwnName("192.0.2.1", 100), "an address of another host");
    }
}
