package dev.difme.exchange.matching;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.sql.DriverManager;
import java.sql.ResultSet;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * ADR-033 report tables, day-partitioned. Needs a real PostgreSQL (DIFME_TEST_PG_URL, e.g.
 * jdbc:postgresql://127.0.0.1:55432/postgres?user=difme): H2 has no declarative partitioning, so there the projections
 * skip the reports (checked here too).
 */
class ReportDaysTest {
    private static final long DAY1 = 1_764_892_800_000L;   // 2025-12-05T00:00Z = 05:30 IST on 2025-12-05
    private static final long DAY2 = DAY1 + 86_400_000L;

    @Test
    void h2HasNoReportTables() throws Exception {
        try (var p = new JdbcTradeProjection("jdbc:h2:mem:nopart;MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "", 4)) {
            assertNull(p.days());
        }
    }

    @Test
    void tradesAndClosesLandInTheirDaysPartitionOnceAndOldDaysDrop() throws Exception {
        String url = System.getenv("DIFME_TEST_PG_URL");
        assumeTrue(url != null && !url.isBlank(), "DIFME_TEST_PG_URL not set");
        try (var c = DriverManager.getConnection(url)) {
            for (String t : List.of("exchange_trade", "exchange_report_trade", "exchange_log", "exchange_close",
                    "exchange_close_rank", "exchange_report_close")) c.createStatement().execute("DROP TABLE IF EXISTS " + t + " CASCADE");
        }
        try (var p = new JdbcTradeProjection(url, null, null, 2)) {
            p.record(1, 100, "award", 7, DAY1, "{}");
            p.record(1, 200, "execution", 7, DAY1 + 1_000, "{}");
            p.record(1, 300, "award", 8, DAY2, "{}");
            p.flush();
        }
        try (var p = new JdbcTradeProjection(url, null, null, 2)) {   // a replay writes nothing new
            assertEquals(1, p.last()[0]);
            assertEquals(300, p.last()[1]);
            p.record(1, 300, "award", 8, DAY2, "{}");
            p.flush();
            assertEquals(List.of("exchange_report_trade_20251205:2", "exchange_report_trade_20251206:1"), partitions(url, "exchange_report_trade"));
            assertEquals(1, p.days().dropBefore(LocalDate.of(2025, 12, 6)));
            assertEquals(List.of("exchange_report_trade_20251206:1"), partitions(url, "exchange_report_trade"));
            assertEquals(1, count(url, "SELECT COUNT(*) FROM exchange_report_trade"));
            assertEquals(3, count(url, "SELECT COUNT(*) FROM exchange_trade"), "the journal table keeps every row");
        }
        try (var p = new JdbcProjection(url, null, null, 4)) {
            p.closed(1, 7, 0, DAY1, 2, ranking(new int[] {5, 3}, new long[] {900, 950}));
            p.closed(2, 8, 0, DAY2, 0, ranking(new int[0], new long[0]));
            p.flush();
            assertEquals(List.of("exchange_report_close_20251205:1", "exchange_report_close_20251206:1"), partitions(url, "exchange_report_close"));
            assertEquals(5, count(url, "SELECT best_node FROM exchange_report_close WHERE seq = 1"));
        }
    }

    private static Ranking ranking(int[] nodes, long[] asks) {
        return new Ranking() {
            public int ranked() { return nodes.length; }
            public int node(int i) { return nodes[i]; }
            public long ask(int i) { return asks[i]; }
            public double score(int i) { return 1.0 / (i + 1); }
        };
    }

    private static List<String> partitions(String url, String parent) throws Exception {
        List<String> out = new ArrayList<>();
        try (var c = DriverManager.getConnection(url);
             ResultSet r = c.createStatement().executeQuery("SELECT c.relname FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid "
                     + "JOIN pg_class p ON p.oid = i.inhparent WHERE p.relname = '" + parent + "' ORDER BY 1")) {
            while (r.next()) out.add(r.getString(1) + ":" + count(url, "SELECT COUNT(*) FROM " + r.getString(1)));
        }
        return out;
    }

    private static int count(String url, String sql) throws Exception {
        try (var c = DriverManager.getConnection(url); ResultSet r = c.createStatement().executeQuery(sql)) {
            r.next();
            return r.getInt(1);
        }
    }
}
