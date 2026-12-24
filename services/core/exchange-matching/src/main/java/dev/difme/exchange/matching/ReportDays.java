package dev.difme.exchange.matching;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.Set;

/**
 * ADR-033 tier 4: the report tables, range-partitioned by IST day (PostgreSQL declarative partitioning, which
 * YugabyteDB's YSQL supports). A report for a day reads one partition; retention drops a whole day with one statement,
 * no row deletes. Partitions are made on first use of a day; {@link #dropBefore} removes old ones. Only on
 * PostgreSQL-compatible databases: elsewhere (H2 in tests) {@link #of} returns null and the projections skip reports.
 */
public final class ReportDays implements AutoCloseable {
    public static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter SUFFIX = DateTimeFormatter.BASIC_ISO_DATE;

    private final Connection conn;
    private final String table;
    private final Set<LocalDate> made = new HashSet<>();

    private ReportDays(Connection conn, String table) {
        this.conn = conn;
        this.table = table;
    }

    /**
     * Creates the partitioned parent ({@code columns} must include {@code day DATE NOT NULL} and a key with day). DDL
     * runs on its own autocommit connection: partitions outlive a rolled-back batch, and YugabyteDB runs DDL outside
     * the data transaction anyway.
     */
    public static ReportDays of(Connection data, String url, String user, String password, String table, String columns)
            throws SQLException {
        if (!"PostgreSQL".equals(data.getMetaData().getDatabaseProductName())) return null;
        Connection conn = java.sql.DriverManager.getConnection(url, user, password);
        conn.setAutoCommit(true);
        try (Statement s = conn.createStatement()) {
            s.execute("CREATE TABLE IF NOT EXISTS " + table + " (" + columns + ") PARTITION BY RANGE (day)");
        }
        return new ReportDays(conn, table);
    }

    public static LocalDate day(long epochMillis) {
        return Instant.ofEpochMilli(epochMillis).atZone(IST).toLocalDate();
    }

    /** Makes the day's partition if this process has not seen it yet (idempotent across processes). */
    public synchronized void ensure(LocalDate day) throws SQLException {
        if (made.contains(day)) return;
        try (Statement s = conn.createStatement()) {
            s.execute("CREATE TABLE IF NOT EXISTS " + table + "_" + SUFFIX.format(day) + " PARTITION OF " + table
                    + " FOR VALUES FROM ('" + day + "') TO ('" + day.plusDays(1) + "')");
        }
        made.add(day);
    }

    boolean isValid(int seconds) throws SQLException {
        return conn.isValid(seconds);
    }

    @Override
    public void close() throws SQLException {
        conn.close();
    }

    /** Drops every day partition before {@code keepFrom}; returns how many. */
    public synchronized int dropBefore(LocalDate keepFrom) throws SQLException {
        int dropped = 0;
        java.util.List<String> old = new java.util.ArrayList<>();
        try (Statement s = conn.createStatement();
             ResultSet r = s.executeQuery("SELECT c.relname FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid "
                     + "JOIN pg_class p ON p.oid = i.inhparent WHERE p.relname = '" + table + "'")) {
            while (r.next()) {
                String name = r.getString(1);
                String suffix = name.substring(name.length() - 8);
                if (LocalDate.parse(suffix, SUFFIX).isBefore(keepFrom)) old.add(name);
            }
        }
        for (String name : old) {
            try (Statement s = conn.createStatement()) {
                s.execute("DROP TABLE IF EXISTS " + name);
            }
            made.remove(LocalDate.parse(name.substring(name.length() - 8), SUFFIX));
            dropped++;
        }
        return dropped;
    }
}
