package dev.difme.vc.store;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * The service's own tables in YugabyteDB (PostgreSQL protocol; H2 in PostgreSQL mode in tests), over a small fixed pool
 * of JDBC connections. Every operation that touches a cap, a nonce or a status runs in one transaction, so a closed
 * mandate is never accepted on a revoked mandate, twice for one nonce, or past the cap (NoExecutionAfterRevocation,
 * NoCapOverflow in DelegatedMandateLifecycle.tla).
 */
public final class Db implements AutoCloseable {
    @FunctionalInterface
    public interface Tx<T> { T run(Connection c) throws SQLException; }

    private final BlockingQueue<Connection> idle;
    private final java.util.concurrent.Semaphore slots;
    private final String url, user, password;

    public Db(String url, String user, String password, int size) throws SQLException {
        this.url = url;
        this.user = user;
        this.password = password;
        idle = new ArrayBlockingQueue<>(size);
        slots = new java.util.concurrent.Semaphore(size);
        try (Connection c = open(); Statement s = c.createStatement()) {
            for (String ddl : DDL) s.execute(ddl);
            c.commit(); // PostgreSQL DDL is transactional: without this the tables vanish on close (H2 commits DDL itself)
        }
    }

    private Connection open() throws SQLException {
        // the driver from this class's loader (DriverManager checks the caller's loader, which differs under Quarkus tests)
        java.util.Properties p = new java.util.Properties();
        p.setProperty("user", user);
        p.setProperty("password", password);
        Connection c = null;
        for (java.sql.Driver d : java.util.ServiceLoader.load(java.sql.Driver.class, Db.class.getClassLoader())) {
            if (d.acceptsURL(url)) { c = d.connect(url, p); break; }
        }
        if (c == null) c = DriverManager.getConnection(url, user, password);
        c.setAutoCommit(false);
        return c;
    }

    static final String[] DDL = {
        """
        CREATE TABLE IF NOT EXISTS vc_mandate (
          id VARCHAR(36) PRIMARY KEY, holder_thumb VARCHAR(120) NOT NULL, jws TEXT NOT NULL, digest VARCHAR(43) NOT NULL,
          holder_jwk TEXT NOT NULL, cnf_jwk TEXT NOT NULL, currency CHAR(3) NOT NULL, max_order BIGINT NOT NULL,
          cap BIGINT NOT NULL, spent BIGINT NOT NULL, monthly_cap BIGINT, counterparties TEXT, action_schema VARCHAR(300) NOT NULL,
          max_depth INT NOT NULL, needs_esign BOOLEAN NOT NULL, state VARCHAR(12) NOT NULL, status_list INT NOT NULL,
          status_idx INT NOT NULL, exp BIGINT NOT NULL, created_at BIGINT NOT NULL, esign_txn VARCHAR(36),
          CONSTRAINT vc_mandate_status UNIQUE (status_list, status_idx))""",
        """
        CREATE TABLE IF NOT EXISTS vc_spend_month (
          mandate_id VARCHAR(36) NOT NULL, period CHAR(7) NOT NULL, spent BIGINT NOT NULL, PRIMARY KEY (mandate_id, period))""",
        """
        CREATE TABLE IF NOT EXISTS vc_nonce (
          mandate_id VARCHAR(36) NOT NULL, nonce VARCHAR(64) NOT NULL, closed_id VARCHAR(36) NOT NULL, amount BIGINT NOT NULL,
          at BIGINT NOT NULL, PRIMARY KEY (mandate_id, nonce))""",
        "CREATE INDEX IF NOT EXISTS vc_nonce_closed ON vc_nonce (mandate_id, closed_id)",
        """
        CREATE TABLE IF NOT EXISTS vc_release (
          mandate_id VARCHAR(36) NOT NULL, closed_id VARCHAR(36) NOT NULL, amount BIGINT NOT NULL, reason VARCHAR(32) NOT NULL,
          at BIGINT NOT NULL, PRIMARY KEY (mandate_id, closed_id))""",
        """
        CREATE TABLE IF NOT EXISTS vc_surface_event (
          jti VARCHAR(64) PRIMARY KEY, mandate_id VARCHAR(36) NOT NULL, action VARCHAR(16) NOT NULL, at BIGINT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS vc_idem (
          k VARCHAR(36) NOT NULL, op VARCHAR(64) NOT NULL, body_hash VARCHAR(43) NOT NULL, status INT NOT NULL,
          response TEXT NOT NULL, at BIGINT NOT NULL, PRIMARY KEY (k, op))""",
        """
        CREATE TABLE IF NOT EXISTS vc_outbox (
          id VARCHAR(36) PRIMARY KEY, aggregate_type VARCHAR(64) NOT NULL, aggregate_id VARCHAR(64) NOT NULL,
          type VARCHAR(128) NOT NULL, payload TEXT NOT NULL, trace_id VARCHAR(64), event_timestamp TIMESTAMP NOT NULL)"""
    };

    /** Runs {@code tx} in one transaction: commits on return, rolls back on any exception. */
    public <T> T tx(Tx<T> tx) {
        try {
            if (!slots.tryAcquire(5, TimeUnit.SECONDS)) throw new IllegalStateException("database: no free connection");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted");
        }
        Connection c = idle.poll();
        try {
            if (c == null) c = open(); // a slot without an idle connection (first use, or one dropped after a failure)
        } catch (SQLException e) {
            slots.release();
            throw new IllegalStateException("database: " + e.getMessage(), e);
        }
        boolean healthy = true;
        try {
            T r = tx.run(c);
            c.commit();
            return r;
        } catch (SQLException e) {
            healthy = rollback(c);
            throw new IllegalStateException("database: " + e.getMessage(), e);
        } catch (RuntimeException e) {
            healthy = rollback(c);
            throw e;
        } finally {
            if (healthy) idle.add(c);
            else try { c.close(); } catch (SQLException ignored) { }
            slots.release();
        }
    }

    private static boolean rollback(Connection c) {
        try {
            c.rollback();
            return c.isValid(1);
        } catch (SQLException e) {
            return false;
        }
    }

    /** SQLSTATE 23505: a unique or primary key already holds this value. */
    public static boolean duplicate(SQLException e) {
        for (Throwable t = e; t != null; t = t.getCause()) if (t instanceof SQLException s && "23505".equals(s.getSQLState())) return true;
        return false;
    }

    @Override
    public void close() {
        Connection c;
        while ((c = idle.poll()) != null) {
            try { c.close(); } catch (SQLException ignored) { }
        }
    }
}
