package dev.difme.spec.store;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * The service's own table in YugabyteDB (PostgreSQL protocol; H2 in PostgreSQL mode in tests), over a small fixed pool
 * of JDBC connections, each operation one transaction (the same pool as vc-mandate-svc's).
 */
public final class Db implements AutoCloseable {
    @FunctionalInterface
    public interface Tx<T> { T run(Connection c) throws SQLException; }

    private static final int ATTEMPTS = 6;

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
        // with "service=" the driver reads user and password from PGSERVICEFILE, each time: they change every 15 minutes (ADR-001)
        if (!url.contains("service=")) {
            p.setProperty("user", user);
            p.setProperty("password", password);
        }
        Connection c = null;
        for (java.sql.Driver d : java.util.ServiceLoader.load(java.sql.Driver.class, Db.class.getClassLoader())) {
            if (d.acceptsURL(url)) { c = d.connect(url, p); break; }
        }
        if (c == null) c = DriverManager.getConnection(url, p);
        c.setAutoCommit(false);
        return c;
    }

    static final String[] DDL = {
        // one row per submission of an intent: the route, why, and the response the principal was given (ADR-038:
        // the route and the reason are recorded, and a request is never silently dropped)
        """
        CREATE TABLE IF NOT EXISTS spec_intent_round (
          intent_id VARCHAR(36) NOT NULL, round INT NOT NULL, open_mandate_id VARCHAR(36) NOT NULL, buyer VARCHAR(255) NOT NULL,
          pack VARCHAR(64) NOT NULL, body_hash VARCHAR(43) NOT NULL, route VARCHAR(16) NOT NULL, status VARCHAR(16) NOT NULL,
          reason TEXT NOT NULL, spec_digest VARCHAR(43), counterexamples TEXT NOT NULL, response TEXT NOT NULL, at BIGINT NOT NULL,
          PRIMARY KEY (intent_id, round))""",
    };

    /**
     * Runs {@code tx} in one transaction: commits on return, rolls back on any exception. A transaction the database gave
     * up for a conflict or a deadlock runs again from the start, so {@code tx} does nothing but its database work.
     */
    public <T> T tx(Tx<T> tx) { return retried(tx, false); }

    /** The same for a look that writes nothing: it takes no locks, so it neither waits for a writer nor holds one up. */
    public <T> T read(Tx<T> tx) { return retried(tx, true); }

    private <T> T retried(Tx<T> tx, boolean readOnly) {
        for (int attempt = 1; ; attempt++) {
            try {
                return once(tx, readOnly);
            } catch (IllegalStateException e) {
                if (attempt == ATTEMPTS || !conflict(e)) throw e;
            }
            try {
                Thread.sleep(java.util.concurrent.ThreadLocalRandom.current().nextLong(5L << attempt) + 1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted");
            }
        }
    }

    private <T> T once(Tx<T> tx, boolean readOnly) {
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
            if (readOnly) c.setReadOnly(true);
            T r = tx.run(c);
            c.commit();
            if (readOnly) c.setReadOnly(false);
            return r;
        } catch (SQLException e) {
            healthy = rollback(c);
            if ("22021".equals(e.getSQLState())) throw new BadText(e);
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

    /** SQLSTATE 22021: PostgreSQL's text can't hold NUL. It came from the caller, and sending it again won't help: a 400. */
    public static final class BadText extends IllegalArgumentException {
        public BadText(SQLException e) { super("a text holds a character that can't be stored", e); }
    }

    private static boolean rollback(Connection c) {
        try {
            c.rollback();
            if (c.isReadOnly()) c.setReadOnly(false);
            return c.isValid(1);
        } catch (SQLException e) {
            return false;
        }
    }

    /** SQLSTATE 40001: a conflict with another transaction; 40P01: a deadlock. YugabyteDB expects the client to try again. */
    private static boolean conflict(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause())
            if (t instanceof SQLException s && ("40001".equals(s.getSQLState()) || "40P01".equals(s.getSQLState()))) return true;
        return false;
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
