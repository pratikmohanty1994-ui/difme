package dev.difme.exchange.matching;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * ADR-033 tier 4: the exchange's queryable archive in YugabyteDB (PostgreSQL protocol). Two feeds write here, both
 * idempotent: {@link LogProjector} (every engine input and close timer, keyed by its log position) and the engine's
 * egress (every close and its ranking, keyed by the close sequence; {@link #closeSink()}). Rows are batched and written
 * with {@code ON CONFLICT DO NOTHING}, so a replay after a crash, or two projectors, change nothing. The first key
 * column is the hash-shard key on YugabyteDB: auction rows spread by position / sequence, which only grow.
 *
 * <p>A batch the database refuses is rolled back whole and the call throws: the feed then starts again from {@link
 * #lastPosition()} (the log) or {@link #takeLostSeq()} (the closes). Both are what this instance itself has stored, not
 * the table's newest row: another member's projector may be ahead. A connection that is gone is replaced on the next row.
 *
 * <p>Single-threaded per instance: the log feed and the close feed each get their own instance (own connection).
 */
public final class JdbcProjection implements LogProjector.Sink, AutoCloseable {
    static final String[] SCHEMA = {
        """
        CREATE TABLE IF NOT EXISTS exchange_log (
          position BIGINT PRIMARY KEY, cluster_time BIGINT NOT NULL, kind VARCHAR(8) NOT NULL, auction_id BIGINT,
          pack INT, node_ref INT, ask_minor BIGINT, max_minor BIGINT, window_ns BIGINT, reputation DOUBLE PRECISION,
          latency_micros BIGINT, w_price DOUBLE PRECISION, w_reputation DOUBLE PRECISION, w_latency DOUBLE PRECISION)""",
        "CREATE INDEX IF NOT EXISTS exchange_log_auction ON exchange_log (auction_id)",
        """
        CREATE TABLE IF NOT EXISTS exchange_close (
          seq BIGINT PRIMARY KEY, auction_id BIGINT NOT NULL, pack INT NOT NULL, closed_at BIGINT NOT NULL, bids INT NOT NULL,
          ranked INT NOT NULL)""",
        "CREATE INDEX IF NOT EXISTS exchange_close_auction ON exchange_close (auction_id)",
        """
        CREATE TABLE IF NOT EXISTS exchange_close_rank (
          seq BIGINT NOT NULL, rank_no INT NOT NULL, node_ref INT NOT NULL, ask_minor BIGINT NOT NULL,
          score DOUBLE PRECISION NOT NULL, PRIMARY KEY (seq, rank_no))""",
        """
        CREATE TABLE IF NOT EXISTS exchange_book_log (
          position BIGINT PRIMARY KEY, cluster_time BIGINT NOT NULL, kind VARCHAR(8) NOT NULL, pack INT NOT NULL,
          order_id BIGINT NOT NULL, owner_ref INT, price_bps INT, quantity_minor BIGINT, max_ticket_minor BIGINT,
          immediate_or_cancel BOOLEAN)""",
        "CREATE INDEX IF NOT EXISTS exchange_book_log_order ON exchange_book_log (order_id)"
    };
    private static final String BOOK = "INSERT INTO exchange_book_log (position, cluster_time, kind, pack, order_id, owner_ref, "
            + "price_bps, quantity_minor, max_ticket_minor, immediate_or_cancel) VALUES (?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING";
    private static final String LAST_POSITION = "SELECT MAX(p) FROM (SELECT COALESCE(MAX(position), 0) AS p FROM exchange_log "
            + "UNION ALL SELECT COALESCE(MAX(position), 0) AS p FROM exchange_book_log) t";
    private static final String LOG = "INSERT INTO exchange_log (position, cluster_time, kind, auction_id, pack, node_ref, ask_minor, "
            + "max_minor, window_ns, reputation, latency_micros, w_price, w_reputation, w_latency) "
            + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING";
    private static final String CLOSE = "INSERT INTO exchange_close (seq, auction_id, pack, closed_at, bids, ranked) "
            + "VALUES (?,?,?,?,?,?) ON CONFLICT DO NOTHING";
    private static final String RANK = "INSERT INTO exchange_close_rank (seq, rank_no, node_ref, ask_minor, score) "
            + "VALUES (?,?,?,?,?) ON CONFLICT DO NOTHING";

    private final String url, user, password;
    private final int batch;
    private Connection conn;         // null: gone, replaced on the next row
    private PreparedStatement log, close, rank, report, book;
    private ReportDays days;         // null without declarative partitioning (H2 in tests)
    private int pending;
    private long lastPosition, storedPosition, lastSeq, storedSeq, written, failures;
    private long lostSeq = Long.MAX_VALUE, pendingSeq = Long.MAX_VALUE; // the lowest close sequence refused / in the batch

    public JdbcProjection(String url, String user, String password, int batch) throws SQLException {
        this.url = url;
        this.user = user;
        this.password = password;
        this.batch = Math.max(1, batch);
        try {
            connect();
            lastPosition = storedPosition = max(LAST_POSITION);
            lastSeq = storedSeq = max("SELECT COALESCE(MAX(seq), 0) FROM exchange_close");
        } catch (SQLException e) {
            disconnect();
            throw e;
        }
    }

    private void connect() throws SQLException {
        conn = DriverManager.getConnection(url, user, password);
        try (Statement s = conn.createStatement()) {
            for (String ddl : SCHEMA) s.execute(ddl);
        }
        conn.setAutoCommit(false);
        log = conn.prepareStatement(LOG);
        close = conn.prepareStatement(CLOSE);
        rank = conn.prepareStatement(RANK);
        book = conn.prepareStatement(BOOK);
        days = ReportDays.of(conn, url, user, password, "exchange_report_close", "day DATE NOT NULL, seq BIGINT NOT NULL, "
                + "auction_id BIGINT NOT NULL, pack INT NOT NULL, closed_at BIGINT NOT NULL, bids INT NOT NULL, ranked INT NOT NULL, "
                + "best_node INT, best_ask_minor BIGINT, PRIMARY KEY (day, seq)");
        report = days == null ? null : conn.prepareStatement("INSERT INTO exchange_report_close (day, seq, auction_id, pack, "
                + "closed_at, bids, ranked, best_node, best_ask_minor) VALUES (?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING");
    }

    /** Closes both connections (closing one closes its statements); the next row opens new ones. */
    private void disconnect() {
        org.agrona.CloseHelper.quietCloseAll(conn, days);
        conn = null;
        days = null;
        report = null;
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

    /** Drops the batch the database refused and goes back to what this instance has stored. */
    private void refused() {
        failures++;
        pending = 0;
        lostSeq = Math.min(lostSeq, pendingSeq);
        pendingSeq = Long.MAX_VALUE;
        lastPosition = storedPosition;
        lastSeq = storedSeq;
        if (conn == null) return;
        boolean usable;
        try {
            conn.rollback();
            log.clearBatch(); book.clearBatch(); close.clearBatch(); rank.clearBatch();
            if (report != null) report.clearBatch();
            usable = conn.isValid(2) && (days == null || days.isValid(2));
        } catch (SQLException e) {
            usable = false;
        }
        if (!usable) disconnect();
    }

    private long max(String sql) throws SQLException {
        try (Statement s = conn.createStatement(); ResultSet r = s.executeQuery(sql)) {
            r.next();
            long v = r.getLong(1);
            conn.commit();
            return v;
        }
    }

    @Override public long lastPosition() { return lastPosition; }

    /** The highest close sequence stored (0 if none): the egress asks CatchUp from here. */
    public long lastSeq() { return lastSeq; }

    /** The lowest close sequence refused since the last call (Long.MAX_VALUE if none): the closes from it on are to be fed again. */
    public long takeLostSeq() {
        long v = lostSeq;
        lostSeq = Long.MAX_VALUE;
        return v;
    }

    private void row(long position, long time, String kind, Long auction, Integer pack, Integer node, Long ask, Long max,
                     Long window, Double rep, Long lat, Double wp, Double wr, Double wl) {
        try {
            connected();
            log.setLong(1, position);
            log.setLong(2, time);
            log.setString(3, kind);
            setLong(4, auction); setInt(5, pack); setInt(6, node); setLong(7, ask); setLong(8, max); setLong(9, window);
            setDouble(10, rep); setLong(11, lat); setDouble(12, wp); setDouble(13, wr); setDouble(14, wl);
            log.addBatch();
            lastPosition = position;
            if (++pending >= batch) flush();
        } catch (SQLException e) {
            refused();
            throw new IllegalStateException("projection row " + position, e);
        }
    }

    private void setLong(int i, Long v) throws SQLException { if (v == null) log.setNull(i, java.sql.Types.BIGINT); else log.setLong(i, v); }
    private void setInt(int i, Integer v) throws SQLException { if (v == null) log.setNull(i, java.sql.Types.INTEGER); else log.setInt(i, v); }
    private void setDouble(int i, Double v) throws SQLException { if (v == null) log.setNull(i, java.sql.Types.DOUBLE); else log.setDouble(i, v); }

    @Override
    public void open(long position, long time, long auctionId, int pack, long max, long windowNanos) {
        row(position, time, "open", auctionId, pack, null, null, max, windowNanos, null, null, null, null, null);
    }

    @Override
    public void bid(long position, long time, long auctionId, int nodeRef, long ask, double reputation, long latencyMicros) {
        row(position, time, "bid", auctionId, null, nodeRef, ask, null, null, reputation, latencyMicros, null, null, null);
    }

    @Override
    public void retune(long position, long time, int pack, double price, double reputation, double latency, long latencyMaxMicros) {
        row(position, time, "retune", null, pack, null, null, null, null, null, latencyMaxMicros, price, reputation, latency);
    }

    /** A CLOB order (offer or intent) from the log: the audit trail of the order book's inputs. */
    @Override
    public void place(long position, long time, int pack, long orderId, int side, int owner, int priceBps, long quantityMinor,
                      long maxTicketMinor, boolean immediateOrCancel) {
        bookRow(position, time, side == 0 ? "offer" : "intent", pack, orderId, owner, priceBps, quantityMinor, maxTicketMinor, immediateOrCancel);
    }

    @Override
    public void cancelOrder(long position, long time, int pack, long orderId) {
        bookRow(position, time, "cancel", pack, orderId, null, null, null, null, null);
    }

    private void bookRow(long position, long time, String kind, int pack, long orderId, Integer owner, Integer price, Long qty,
                         Long ticket, Boolean ioc) {
        try {
            connected();
            book.setLong(1, position);
            book.setLong(2, time);
            book.setString(3, kind);
            book.setInt(4, pack);
            book.setLong(5, orderId);
            if (owner == null) book.setNull(6, java.sql.Types.INTEGER); else book.setInt(6, owner);
            if (price == null) book.setNull(7, java.sql.Types.INTEGER); else book.setInt(7, price);
            if (qty == null) book.setNull(8, java.sql.Types.BIGINT); else book.setLong(8, qty);
            if (ticket == null) book.setNull(9, java.sql.Types.BIGINT); else book.setLong(9, ticket);
            if (ioc == null) book.setNull(10, java.sql.Types.BOOLEAN); else book.setBoolean(10, ioc);
            book.addBatch();
            lastPosition = position;
            if (++pending >= batch) flush();
        } catch (SQLException e) {
            refused();
            throw new IllegalStateException("projection row " + position, e);
        }
    }

    @Override
    public void closeTimer(long position, long time, long auctionId) {
        row(position, time, "close", auctionId, null, null, null, null, null, null, null, null, null, null);
    }

    /** A close from the engine's egress (sequence, ranking best first); rows are written on the next flush. */
    public void closed(long seq, long auctionId, int pack, long closedAt, int bids, Ranking r) {
        pendingSeq = Math.min(pendingSeq, seq);
        try {
            connected();
            close.setLong(1, seq); close.setLong(2, auctionId); close.setInt(3, pack); close.setLong(4, closedAt);
            close.setInt(5, bids); close.setInt(6, r.ranked());
            close.addBatch();
            if (days != null) {
                java.time.LocalDate day = ReportDays.day(closedAt);
                days.ensure(day);
                report.setObject(1, day);
                report.setLong(2, seq); report.setLong(3, auctionId); report.setInt(4, pack); report.setLong(5, closedAt);
                report.setInt(6, bids); report.setInt(7, r.ranked());
                if (r.ranked() > 0) { report.setInt(8, r.node(0)); report.setLong(9, r.ask(0)); }
                else { report.setNull(8, java.sql.Types.INTEGER); report.setNull(9, java.sql.Types.BIGINT); }
                report.addBatch();
            }
            for (int i = 0; i < r.ranked(); i++) {
                rank.setLong(1, seq); rank.setInt(2, i); rank.setInt(3, r.node(i)); rank.setLong(4, r.ask(i)); rank.setDouble(5, r.score(i));
                rank.addBatch();
            }
            lastSeq = Math.max(lastSeq, seq);
            if (++pending >= batch) flush();
        } catch (SQLException e) {
            refused();   // whole: a close is never stored without its ranking and its report row
            throw new IllegalStateException("projection close " + seq, e);
        }
    }

    @Override
    public void flush() {
        if (pending == 0) return;
        try {
            log.executeBatch();
            book.executeBatch();
            close.executeBatch();
            rank.executeBatch();
            if (report != null) report.executeBatch();
            conn.commit();
            written += pending;
            pending = 0;
            storedPosition = lastPosition;
            storedSeq = lastSeq;
            pendingSeq = Long.MAX_VALUE;
        } catch (SQLException e) {
            refused();
            throw new IllegalStateException("projection flush failed", e);
        }
    }

    /** The close report's day partitions (null without partitioning). */
    public ReportDays days() { return days; }

    public long written() { return written; }

    public long failures() { return failures; }

    @Override
    public void close() throws SQLException {
        try { flush(); } finally { disconnect(); }
    }
}
