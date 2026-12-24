package dev.difme.exchange.matching;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * ADR-033 tier 4: exchange-svc's awards and fills in YugabyteDB, one row per {@link TradeJournal} record keyed by
 * (recording, position), batched and {@code ON CONFLICT DO NOTHING} like {@link JdbcProjection}. Kinds: award,
 * no-match, execution (the fill: who bought, what was held), fulfilment, return; the body is the record's JSON.
 */
public final class JdbcTradeProjection implements TradeProjector.Sink, AutoCloseable {
    static final String[] SCHEMA = {
        """
        CREATE TABLE IF NOT EXISTS exchange_trade (
          recording_id BIGINT NOT NULL, position BIGINT NOT NULL, kind VARCHAR(32) NOT NULL, auction_id BIGINT NOT NULL,
          at_ms BIGINT NOT NULL, body TEXT NOT NULL, PRIMARY KEY (recording_id, position))""",
        "CREATE INDEX IF NOT EXISTS exchange_trade_auction ON exchange_trade (auction_id)"
    };
    private static final String INSERT = "INSERT INTO exchange_trade (recording_id, position, kind, auction_id, at_ms, body) "
            + "VALUES (?,?,?,?,?,?) ON CONFLICT DO NOTHING";

    private final String url, user, password;
    private Connection conn;           // null: gone, replaced on the next row
    private PreparedStatement insert, report;
    private volatile ReportDays days;  // null when the database has no declarative partitioning (H2 in tests)
    private final int batch;
    private int pending;
    private long[] last;
    private volatile long[] committed;   // what the table holds for sure: the journal's retention reads this
    private long written, failures;

    public JdbcTradeProjection(String url, String user, String password, int batch) throws SQLException {
        this.url = url;
        this.user = user;
        this.password = password;
        this.batch = Math.max(1, batch);
        try {
            connect();
            last = committed = stored();
        } catch (SQLException e) {
            disconnect();
            throw e;
        }
    }

    private void connect() throws SQLException {
        conn = DriverManager.getConnection(url, user, password);
        try (Statement s = conn.createStatement()) {
            for (String ddl : SCHEMA) s.execute(ddl);
            // state records ("s.<kind>", ADR-033) need more than the 16 characters trade kinds had
            s.execute("ALTER TABLE exchange_trade ALTER COLUMN kind SET DATA TYPE VARCHAR(32)");
        }
        conn.setAutoCommit(false);
        insert = conn.prepareStatement(INSERT);
        days = ReportDays.of(conn, url, user, password, "exchange_report_trade", "day DATE NOT NULL, recording_id BIGINT NOT NULL, "
                + "position BIGINT NOT NULL, kind VARCHAR(32) NOT NULL, auction_id BIGINT NOT NULL, at_ms BIGINT NOT NULL, "
                + "body TEXT NOT NULL, PRIMARY KEY (day, recording_id, position)");
        report = days == null ? null : conn.prepareStatement("INSERT INTO exchange_report_trade (day, recording_id, position, "
                + "kind, auction_id, at_ms, body) VALUES (?,?,?,?,?,?,?) ON CONFLICT DO NOTHING");
    }

    /** Closes both connections (closing one closes its statements); the next row opens new ones. */
    private void disconnect() {
        org.agrona.CloseHelper.quietCloseAll(conn, days);
        conn = null;
    }

    private void connected() throws SQLException {
        if (conn != null) return;
        try {
            connect();
        } catch (SQLException e) {
            disconnect();
            throw e;
        }
    }

    /** Drops the batch the database refused; the projector replays from what is committed. */
    private void refused() {
        failures++;
        pending = 0;
        last = committed;
        if (conn == null) return;
        boolean usable;
        try {
            conn.rollback();
            insert.clearBatch();
            if (report != null) report.clearBatch();
            usable = conn.isValid(2) && (days == null || days.isValid(2));
        } catch (SQLException e) {
            usable = false;
        }
        if (!usable) disconnect();
    }

    private long[] stored() throws SQLException {
        try (Statement s = conn.createStatement();
             ResultSet r = s.executeQuery("SELECT recording_id, MAX(position) FROM exchange_trade WHERE recording_id = "
                     + "(SELECT MAX(recording_id) FROM exchange_trade) GROUP BY recording_id")) {
            long[] out = r.next() ? new long[] {r.getLong(1), r.getLong(2)} : new long[] {-1, 0};
            conn.commit();
            return out;
        }
    }

    @Override
    public long[] last() { return last; }

    @Override
    public void record(long recordingId, long position, String kind, long auctionId, long atMillis, String body) {
        try {
            connected();
            insert.setLong(1, recordingId);
            insert.setLong(2, position);
            insert.setString(3, kind);
            insert.setLong(4, auctionId);
            insert.setLong(5, atMillis);
            insert.setString(6, body);
            insert.addBatch();
            if (days != null && !kind.startsWith("s.")) {   // state records (ADR-033) are not trades: not in the report
                java.time.LocalDate day = ReportDays.day(atMillis);
                days.ensure(day);
                report.setObject(1, day);
                report.setLong(2, recordingId); report.setLong(3, position); report.setString(4, kind);
                report.setLong(5, auctionId); report.setLong(6, atMillis); report.setString(7, body);
                report.addBatch();
            }
            last = new long[] {recordingId, position};
            if (++pending >= batch) flush();
        } catch (SQLException e) {
            refused();
            throw new IllegalStateException("trade row " + recordingId + "/" + position, e);
        }
    }

    @Override
    public void flush() {
        if (pending == 0) return;
        try {
            insert.executeBatch();
            if (report != null) report.executeBatch();
            conn.commit();
            written += pending;
            pending = 0;
            committed = last;
        } catch (SQLException e) {
            refused();
            throw new IllegalStateException("trade projection flush failed", e);
        }
    }

    /** The newest (recording, position) committed; retention never purges past it. */
    public long[] committed() { return committed; }

    /** The report table's day partitions (null without partitioning): retention drops old days through it. */
    public ReportDays days() { return days; }

    public long written() { return written; }

    public long failures() { return failures; }

    @Override
    public void close() throws SQLException {
        try { flush(); } finally {
            disconnect();
        }
    }
}
