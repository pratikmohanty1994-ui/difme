package dev.difme.exchange.matching;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.aeron.archive.client.AeronArchive;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** ADR-033: exchange-svc's journal survives a restart as one recording and projects each record once. */
class TradeJournalTest {

    @Test
    void journalsAwardsAndFillsAndProjectsEachOnceAcrossARestart() throws Exception {
        Path dir = Files.createTempDirectory("difme-journal");
        String url = "jdbc:h2:mem:trades;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
        try (MediaDriver driver = MediaDriver.launchEmbedded(new MediaDriver.Context().threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnStart(true).dirDeleteOnShutdown(true))) {
            String aeronDir = driver.aeronDirectoryName();
            long first;
            try (TradeJournal j = TradeJournal.launch(aeronDir, dir.toFile())) {
                assertTrue(j.append("award", 7, 1_000, "{\"winner\":3}") > 0);
                assertTrue(j.append("execution", 7, 1_010, "{\"fulfilled\":true,\"note\":\"₹ held\"}") > 0);
                first = project(aeronDir, url, 2);
            }
            try (TradeJournal j = TradeJournal.launch(aeronDir, dir.toFile())) {
                assertTrue(j.recordingId() >= 0, "the recording is extended, not replaced");
                assertTrue(j.append("award", 8, 2_000, "{\"winner\":5}") > 0);
                project(aeronDir, url, 3);   // a fresh projector: only the new record is written
            }
            try (var c = DriverManager.getConnection(url, "sa", "");
                 ResultSet r = c.createStatement().executeQuery(
                         "SELECT recording_id, kind, auction_id, at_ms, body FROM exchange_trade ORDER BY position")) {
                List<String> rows = new ArrayList<>();
                while (r.next()) {
                    assertEquals(first, r.getLong(1));
                    rows.add(r.getString(2) + ":" + r.getLong(3) + ":" + r.getLong(4) + ":" + r.getString(5));
                }
                assertEquals(List.of("award:7:1000:{\"winner\":3}", "execution:7:1010:{\"fulfilled\":true,\"note\":\"₹ held\"}",
                        "award:8:2000:{\"winner\":5}"), rows);
            }
        }
    }

    @Test
    void purgesOnlyWhatTheDatabaseHolds() throws Exception {
        Path dir = Files.createTempDirectory("difme-journal-purge");
        String url = "jdbc:h2:mem:purge;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
        String big = "{\"pad\":\"" + "x".repeat(60_000) + "\"}";
        try (MediaDriver driver = MediaDriver.launchEmbedded(new MediaDriver.Context().threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnStart(true).dirDeleteOnShutdown(true));
             TradeJournal j = TradeJournal.launch(driver.aeronDirectoryName(), dir.toFile())) {
            for (int i = 0; i < 300; i++) assertTrue(j.append("award", i, i, big) > 0);   // ~18 MiB: two segments
            try (AeronArchive a = TradeJournal.connect(driver.aeronDirectoryName())) {
                long rec = TradeJournal.recordingOf(a);
                assertEquals(0, TradeJournal.purge(a, rec, 0, 0), "nothing projected, nothing purged");
                project(driver.aeronDirectoryName(), url, 300);
                assertEquals(0, TradeJournal.purge(a, rec, j.position(), 8L << 20), "the kept tail reaches into segment 0");
                assertEquals(1, TradeJournal.purge(a, rec, j.position(), 0));
                assertEquals(TradeJournal.SEGMENT_LENGTH, a.getStartPosition(rec));
            }
        }
    }

    /** Runs a projector until the table holds {@code rows} rows; returns their recording id. */
    private static long project(String aeronDir, String url, int rows) throws Exception {
        try (AeronArchive archive = TradeJournal.connect(aeronDir);
             JdbcTradeProjection sink = new JdbcTradeProjection(url, "sa", "", 16)) {
            TradeProjector p = new TradeProjector(archive, sink, "aeron:ipc?term-length=64k", 4002);
            long deadline = System.nanoTime() + 10_000_000_000L;
            while (count(url) < rows) {
                p.doWork();
                if (System.nanoTime() > deadline) throw new AssertionError("projected " + count(url) + " of " + rows);
                Thread.onSpinWait();
            }
            p.onClose();
            assertEquals(rows, count(url));
            return sink.last()[0];
        }
    }

    private static int count(String url) throws Exception {
        try (var c = DriverManager.getConnection(url, "sa", "");
             ResultSet r = c.createStatement().executeQuery("SELECT COUNT(*) FROM exchange_trade")) {
            r.next();
            return r.getInt(1);
        }
    }
}
