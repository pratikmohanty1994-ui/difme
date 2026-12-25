package dev.difme.flink.archive;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.List;
import org.apache.flink.table.api.EnvironmentSettings;
import org.apache.flink.table.api.TableEnvironment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EventArchiveJobTest {
    @Test
    void anOlderTableGetsTheArchiveTimeOnceAndKeepsItsRows(@TempDir Path dir) throws Exception {
        TableEnvironment t = TableEnvironment.create(EnvironmentSettings.inBatchMode());
        t.executeSql("CREATE CATALOG lake WITH ('type' = 'iceberg', 'catalog-type' = 'hadoop', 'warehouse' = '" + dir.toUri() + "')");
        t.executeSql("CREATE DATABASE lake.events");
        t.executeSql("CREATE TABLE lake.events.payment_events (event_id STRING, payload STRING)");
        t.executeSql("INSERT INTO lake.events.payment_events VALUES ('e1', '{}')").await();
        EventArchiveJob.addArchiveTime(t);
        EventArchiveJob.addArchiveTime(t);
        assertEquals(List.of("event_id", "payload", "archived_at"), t.from("lake.events.payment_events").getResolvedSchema().getColumnNames());
        t.executeSql("INSERT INTO lake.events.payment_events VALUES ('e2', '{}', TIMESTAMP '2026-12-25 10:00:00')").await();
        try (var rows = t.executeSql("SELECT event_id, archived_at FROM lake.events.payment_events ORDER BY event_id").collect()) {
            assertEquals("+I[e1, null]", rows.next().toString());
            assertEquals("+I[e2, 2026-12-25T10:00]", rows.next().toString());
        }
    }
}
