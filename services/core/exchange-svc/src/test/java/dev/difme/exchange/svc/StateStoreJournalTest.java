package dev.difme.exchange.svc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.difme.exchange.matching.JdbcTradeProjection;
import dev.difme.exchange.matching.TradeJournal;
import dev.difme.exchange.matching.TradeProjector;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.agrona.concurrent.AgentRunner;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.junit.jupiter.api.Test;

/**
 * ADR-033: the state store without write-behind. Records go to the trade journal when put (an unchanged record is not
 * journaled again); after a restart the store loads the newest version of each key from the journal's projection once
 * the projector holds the whole journal, including what was appended just before the stop.
 */
class StateStoreJournalTest {
    record Mandate(long id, long budgetLeftMinor) {}

    @Test
    void recordsAreJournaledAndRestoredNewestPerKey() throws Exception {
        String url = "jdbc:h2:mem:state;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
        Path dir = Files.createTempDirectory("difme-state-journal");
        try (MediaDriver driver = MediaDriver.launchEmbedded(new MediaDriver.Context().threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnStart(true).dirDeleteOnShutdown(true))) {
            String aeronDir = driver.aeronDirectoryName();
            try (TradeJournal j = TradeJournal.launch(aeronDir, dir.toFile())) {
                StateStore store = StateStore.journalFirst(j, url, "sa", "");
                store.put("mandate", 17L, new Mandate(17, 100));
                store.put("settings", "fr01-buy", Map.of("windowMs", 50));
                store.put("mandate", 17L, new Mandate(17, 60));
                store.put("mandate", 17L, new Mandate(17, 60));     // unchanged: not journaled again
                store.put("mandate", 18L, new Mandate(18, 5));
                assertEquals(4, j.appended());
                store.close();
                // stopped before any projector ran: the records are only in the journal
            }
            try (TradeJournal j = TradeJournal.launch(aeronDir, dir.toFile());
                 var archive = TradeJournal.connect(aeronDir)) {
                var sink = new JdbcTradeProjection(url, "sa", "", 16);
                var projector = new TradeProjector(archive, sink, "aeron:ipc?term-length=1m", 4002);
                var runner = new AgentRunner(new BackoffIdleStrategy(1, 1, 1_000, 100_000), Throwable::printStackTrace, null, projector);
                AgentRunner.startOnThread(runner);
                try {
                    StateStore store = StateStore.journalFirst(j, url, "sa", "");
                    assertTrue(projector.awaitCaughtUp(20_000), "the projection caught up with the journal");
                    List<com.fasterxml.jackson.databind.JsonNode> mandates = store.load("mandate");
                    assertEquals(2, mandates.size());
                    assertEquals(60, mandates.get(0).get("budgetLeftMinor").asLong());
                    assertEquals(18, mandates.get(1).get("id").asLong());
                    assertEquals(50, store.load("settings").get(0).get("windowMs").asInt());
                    assertEquals(0, store.migrateLegacy(), "state records exist: nothing to move");
                    store.put("mandate", 18L, new Mandate(18, 1));
                    assertTrue(projector.awaitCaughtUp(20_000));
                    assertEquals(1, store.load("mandate").get(1).get("budgetLeftMinor").asLong());
                    store.close();
                } finally {
                    runner.close();
                    sink.close();
                }
            }
        }
    }
}
