package dev.difme.exchange.svc;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Durable exchange state (decided 2026-11-21: DIFME's own data lives in YugabyteDB). Keeps the latest version of each
 * record, keyed by kind and id, in one table. Writes never block the caller: {@link #put} only records the newest value
 * in memory, and one background writer upserts the pending records in batches, so a record changed ten times between
 * two flushes is written once. A crash loses at most the last flush interval; {@link #close} flushes everything.
 * Open auctions (≈50 ms) are not stored.
 *
 * <p><b>Journal-first (ADR-033, 2026-12-06), the mode a deployment with a trade journal runs:</b> no write-behind.
 * {@link #put} appends the record to exchange-svc's trade journal (an Aeron Archive recording on the pod's volume) before
 * it returns, as {@code s.<kind>}; the journal's projector writes it to {@code exchange_trade}; {@link #load} reads the
 * newest version of each key from there, once the projector holds the whole journal. A crash loses nothing that was
 * acknowledged. The old {@code exchange.state} table is read once, on the first journal-first start, and its records
 * are journaled ({@link #migrateLegacy}); it is not written any more.
 */
public final class StateStore implements AutoCloseable {
    private static final org.jboss.logging.Logger LOG = org.jboss.logging.Logger.getLogger(StateStore.class);
    public static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final String url, user, password;
    private final long flushMillis;
    private final Map<String, String> pending = new LinkedHashMap<>();   // "kind\u0000id" -> JSON, newest wins
    private final Object lock = new Object();
    private final Thread writer;
    private volatile boolean closed;
    private Connection conn;
    private final dev.difme.exchange.matching.TradeJournal journal;   // journal-first when set
    final AtomicLong written = new AtomicLong(), failures = new AtomicLong();

    /** Disabled store: everything stays in memory (tests, local runs). */
    public static StateStore none() {
        return new StateStore();
    }

    private StateStore() {
        url = user = password = null;
        flushMillis = 0;
        writer = null;
        journal = null;
    }

    /** Journal-first: records go to the trade journal; loads read its projection (see the class comment). */
    public static StateStore journalFirst(dev.difme.exchange.matching.TradeJournal journal, String url, String user, String password)
            throws SQLException {
        return new StateStore(journal, url, user, password);
    }

    private StateStore(dev.difme.exchange.matching.TradeJournal journal, String url, String user, String password) throws SQLException {
        this.url = url;
        this.user = user;
        this.password = password;
        this.flushMillis = 0;
        this.writer = null;
        this.journal = journal;
        conn = connect();
    }

    /** The journal kind of a state record. */
    static String journalKind(String kind) {
        return "s." + kind;
    }

    record Versioned(String key, JsonNode v) {}

    /**
     * First journal-first start on a database the write-behind filled: journals every record of {@code exchange.state}
     * (oldest change first) unless state records are already in the journal's projection. Returns how many.
     */
    public int migrateLegacy() {
        if (journal == null) return 0;
        try (Statement st = conn().createStatement()) {
            try (ResultSet r = st.executeQuery("SELECT 1 FROM exchange_trade WHERE kind LIKE 's.%' LIMIT 1")) {
                if (r.next()) return 0;
            }
            boolean legacy;
            try (ResultSet r = conn().getMetaData().getTables(null, "exchange", "state", null)) { legacy = r.next(); }
            if (!legacy) return 0;
            int n = 0;
            try (ResultSet r = st.executeQuery("SELECT kind, id, body::text FROM exchange.state ORDER BY updated_at")) {
                while (r.next()) {
                    append(r.getString(1), r.getString(2), JSON.readTree(r.getString(3)));
                    n++;
                }
            }
            return n;
        } catch (Exception e) {
            throw new IllegalStateException("cannot move exchange.state into the journal: " + e.getMessage(), e);
        }
    }

    /** kind + id -> the last body journaled: an unchanged record is not journaled again. */
    private final Map<String, String> lastJournaled = new java.util.concurrent.ConcurrentHashMap<>();

    private void append(String kind, Object id, JsonNode value) throws Exception {
        String body = JSON.writeValueAsString(new Versioned(String.valueOf(id), value));
        String k = kind + '\u0000' + id;
        if (body.equals(lastJournaled.get(k))) return;
        long numeric = id instanceof Number n ? n.longValue() : 0;
        if (journal.append(journalKind(kind), numeric, System.currentTimeMillis(), body) < 0) {
            failures.incrementAndGet();
            throw new IllegalStateException("the trade journal refused " + kind + " " + id);
        }
        lastJournaled.put(k, body);
        written.incrementAndGet();
    }

    public StateStore(String url, String user, String password, long flushMillis) throws SQLException {
        this.url = url;
        this.user = user;
        this.password = password;
        this.flushMillis = flushMillis;
        this.journal = null;
        conn = connect();
        try (Statement s = conn.createStatement()) {
            s.execute("CREATE SCHEMA IF NOT EXISTS exchange");
            s.execute("CREATE TABLE IF NOT EXISTS exchange.state (kind text NOT NULL, id text NOT NULL, body jsonb NOT NULL,"
                    + " updated_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY (kind, id))");
        }
        writer = Thread.ofVirtual().name("exchange-state-writer").start(this::run);
    }

    public boolean enabled() {
        return writer != null || journal != null;
    }

    public boolean journalFirst() {
        return journal != null;
    }

    public int pending() {
        synchronized (lock) { return pending.size(); }
    }

    /** Records the newest value of a record; written by the background writer. No-op when disabled. */
    public void put(String kind, Object id, Object value) {
        if (journal != null) {
            try {
                append(kind, id, JSON.valueToTree(value));
            } catch (Exception e) {
                LOG.errorf("exchange state not journaled: %s %s: %s", kind, id, e.getMessage());
            }
            return;
        }
        if (writer == null || closed) return;
        String body;
        try {
            body = JSON.writeValueAsString(value);
        } catch (Exception e) {
            failures.incrementAndGet();
            LOG.errorf(e, "cannot serialise %s %s", kind, id);
            return;
        }
        synchronized (lock) { pending.put(kind + '\u0000' + id, body); }
    }

    /** Every stored record of a kind (startup). Empty when disabled. */
    public List<JsonNode> load(String kind) {
        List<JsonNode> out = new ArrayList<>();
        if (journal != null) {
            Map<String, JsonNode> newest = new LinkedHashMap<>();
            try (PreparedStatement ps = conn().prepareStatement(
                    "SELECT body FROM exchange_trade WHERE kind = ? ORDER BY recording_id, position")) {
                ps.setString(1, journalKind(kind));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Versioned v = JSON.readValue(rs.getString(1), Versioned.class);
                        newest.remove(v.key());   // keep the order of last change
                        newest.put(v.key(), v.v());
                    }
                }
            } catch (Exception e) {
                throw new IllegalStateException("cannot load exchange state (" + kind + ") from the journal: " + e.getMessage(), e);
            }
            out.addAll(newest.values());
            return out;
        }
        if (writer == null) return out;
        try (PreparedStatement ps = conn().prepareStatement("SELECT body::text FROM exchange.state WHERE kind = ? ORDER BY updated_at")) {
            ps.setString(1, kind);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(JSON.readTree(rs.getString(1)));
            }
        } catch (Exception e) {
            // Starting without the stored state would hand out wrong budgets and lose orders: fail the start instead.
            throw new IllegalStateException("cannot load exchange state (" + kind + "): " + e.getMessage(), e);
        }
        return out;
    }

    private void run() {
        while (!closed) {
            try {
                TimeUnit.MILLISECONDS.sleep(flushMillis);
            } catch (InterruptedException e) {
                break;
            }
            flush();
        }
    }

    /** Writes everything pending; on failure the records stay pending (newer values still replace them) and retry. */
    public synchronized void flush() {
        if (writer == null) return;
        Map<String, String> batch;
        synchronized (lock) {
            if (pending.isEmpty()) return;
            batch = new LinkedHashMap<>(pending);
            pending.clear();
        }
        try (PreparedStatement ps = conn().prepareStatement("INSERT INTO exchange.state (kind, id, body, updated_at)"
                + " VALUES (?, ?, ?::jsonb, now()) ON CONFLICT (kind, id) DO UPDATE SET body = EXCLUDED.body, updated_at = now()")) {
            for (var e : batch.entrySet()) {
                int cut = e.getKey().indexOf('\u0000');
                ps.setString(1, e.getKey().substring(0, cut));
                ps.setString(2, e.getKey().substring(cut + 1));
                ps.setString(3, e.getValue());
                ps.addBatch();
            }
            ps.executeBatch();
            written.addAndGet(batch.size());
        } catch (SQLException e) {
            failures.incrementAndGet();
            LOG.warnf("exchange state write failed (%d records kept for retry): %s", batch.size(), e.getMessage());
            synchronized (lock) {
                batch.forEach(pending::putIfAbsent);   // a newer value written meanwhile wins
            }
            closeQuietly();
        }
    }

    private Connection conn() throws SQLException {
        if (conn == null || conn.isClosed()) conn = connect();
        return conn;
    }

    private Connection connect() throws SQLException {
        Connection c = DriverManager.getConnection(url, user, password);
        c.setAutoCommit(true);
        return c;
    }

    private void closeQuietly() {
        try {
            if (conn != null) conn.close();
        } catch (SQLException ignored) {
            // reconnected on the next flush
        }
        conn = null;
    }

    @Override
    public void close() {
        if (journal != null) { closeQuietly(); return; }
        if (writer == null) return;
        closed = true;
        writer.interrupt();
        for (int i = 0; i < 3 && pending() > 0; i++) flush();
        if (pending() > 0) LOG.errorf("exchange state: %d records not written at shutdown", pending());
        closeQuietly();
    }
}
