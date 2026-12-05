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
          recording_id BIGINT NOT NULL, position BIGINT NOT NULL, kind VARCHAR(16) NOT NULL, auction_id BIGINT NOT NULL,
          at_ms BIGINT NOT NULL, body TEXT NOT NULL, PRIMARY KEY (recording_id, position))""",
        "CREATE INDEX IF NOT EXISTS exchange_trade_auction ON exchange_trade (auction_id)"
    };
    private static final String INSERT = "INSERT INTO exchange_trade (recording_id, position, kind, auction_id, at_ms, body) "
            + "VALUES (?,?,?,?,?,?) ON CONFLICT DO NOTHING";

    private final Connection conn;
    private final PreparedStatement insert;
    private final int batch;
    private int pending;
    private long[] last;
    private volatile long[] committed;   // what the table holds for sure: the journal's retention reads this
    private long written, failures;

    public JdbcTradeProjection(String url, String user, String password, int batch) throws SQLException {
        conn = DriverManager.getConnection(url, user, password);
        this.batch = Math.max(1, batch);
        try (Statement s = conn.createStatement()) {
            for (String ddl : SCHEMA) s.execute(ddl);
        }
        conn.setAutoCommit(false);
        insert = conn.prepareStatement(INSERT);
        last = committed = stored();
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
            insert.setLong(1, recordingId);
            insert.setLong(2, position);
            insert.setString(3, kind);
            insert.setLong(4, auctionId);
            insert.setLong(5, atMillis);
            insert.setString(6, body);
            insert.addBatch();
            last = new long[] {recordingId, position};
            if (++pending >= batch) flush();
        } catch (SQLException e) {
            throw new IllegalStateException("trade row " + recordingId + "/" + position, e);
        }
    }

    @Override
    public void flush() {
        if (pending == 0) return;
        try {
            insert.executeBatch();
            conn.commit();
            written += pending;
            pending = 0;
            committed = last;
        } catch (SQLException e) {
            failures++;
            pending = 0;
            try {
                conn.rollback();
                insert.clearBatch();
                last = stored();   // the projector replays from what the table holds
            } catch (SQLException ignored) {
                // connection gone: the process restarts and reloads the key
            }
            throw new IllegalStateException("trade projection flush failed", e);
        }
    }

    /** The newest (recording, position) committed; retention never purges past it. */
    public long[] committed() { return committed; }

    public long written() { return written; }

    public long failures() { return failures; }

    @Override
    public void close() throws SQLException {
        try { flush(); } finally { conn.close(); }
    }
}
