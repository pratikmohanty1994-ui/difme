package dev.difme.offermate.store;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * The service's own tables in YugabyteDB (PostgreSQL protocol; H2 in PostgreSQL mode in tests), over a small fixed
 * pool of JDBC connections, each operation one transaction (the same pool as spec-compiler's and vc-mandate-svc's).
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
        // the shopper is the verified token subject the edge sets (X-Difme-Customer); the phone is kept masked only
        """
        CREATE TABLE IF NOT EXISTS om_customer (
          sub VARCHAR(128) PRIMARY KEY, name VARCHAR(60) NOT NULL, phone_masked VARCHAR(24) NOT NULL, created_at BIGINT NOT NULL)""",
        // an address is one AES-GCM ciphertext sealed by the security module, bound to its owner and id (AAD)
        """
        CREATE TABLE IF NOT EXISTS om_address (
          id VARCHAR(36) PRIMARY KEY, customer VARCHAR(128) NOT NULL, sealed TEXT NOT NULL, is_default BOOLEAN NOT NULL,
          created_at BIGINT NOT NULL)""",
        "CREATE INDEX IF NOT EXISTS om_address_customer ON om_address (customer)",
        // a card the agent PSP enrolled: a reference, the bank, the BIN and the last four digits; never the number
        """
        CREATE TABLE IF NOT EXISTS om_card (
          ref VARCHAR(64) PRIMARY KEY, customer VARCHAR(128) NOT NULL, bank VARCHAR(40) NOT NULL, network VARCHAR(12) NOT NULL,
          bin CHAR(6) NOT NULL, last4 CHAR(4) NOT NULL, created_at BIGINT NOT NULL)""",
        "CREATE INDEX IF NOT EXISTS om_card_customer ON om_card (customer)",
        // a card page the agent PSP opened for the shopper (enrolment id), until it gives a card or expires
        """
        CREATE TABLE IF NOT EXISTS om_card_enrolment (
          id VARCHAR(64) PRIMARY KEY, customer VARCHAR(128) NOT NULL, created_at BIGINT NOT NULL, expires_at BIGINT NOT NULL)""",
        "CREATE INDEX IF NOT EXISTS om_card_enrolment_customer ON om_card_enrolment (customer)",
        // the shopper's open mandate for the agent (vc-mandate-svc holds the signed one): DRAFT until registered
        """
        CREATE TABLE IF NOT EXISTS om_allowance (
          mandate_id VARCHAR(36) PRIMARY KEY, customer VARCHAR(128) NOT NULL, state VARCHAR(10) NOT NULL, mandate TEXT NOT NULL,
          digest VARCHAR(43) NOT NULL, per_order BIGINT NOT NULL, monthly BIGINT NOT NULL, expires_at BIGINT NOT NULL,
          created_at BIGINT NOT NULL)""",
        "CREATE INDEX IF NOT EXISTS om_allowance_customer ON om_allowance (customer, created_at)",
        // what happened to an allowance, for the shopper's own record of it: signed, approved with the card, paused, ended
        """
        CREATE TABLE IF NOT EXISTS om_allowance_event (
          mandate_id VARCHAR(36) NOT NULL, at BIGINT NOT NULL, kind VARCHAR(20) NOT NULL, PRIMARY KEY (mandate_id, at, kind))""",
        "CREATE INDEX IF NOT EXISTS om_allowance_ending ON om_allowance (expires_at)",
        // what an allowance lets the agent buy on its own (address and card references, least saving) and its card mandate
        """
        CREATE TABLE IF NOT EXISTS om_budget (
          mandate_id VARCHAR(36) PRIMARY KEY, doc TEXT NOT NULL)""",
        // a run the agent carries on by itself under a budget, until it is bought, stops or needs the shopper.
        // lease_until: held, or not to be looked at again, until then (a price that is waited for); drop_at: given up then
        """
        CREATE TABLE IF NOT EXISTS om_run_auto (
          run_id VARCHAR(36) PRIMARY KEY, customer VARCHAR(128) NOT NULL, lease_until BIGINT NOT NULL, drop_at BIGINT NOT NULL)""",
        "CREATE INDEX IF NOT EXISTS om_run_auto_due ON om_run_auto (lease_until)",
        // a request to the agent, from ask to approval; version guards concurrent moves of the same run
        """
        CREATE TABLE IF NOT EXISTS om_run (
          id VARCHAR(36) PRIMARY KEY, customer VARCHAR(128) NOT NULL, doc TEXT NOT NULL, version INT NOT NULL,
          created_at BIGINT NOT NULL)""",
        "CREATE INDEX IF NOT EXISTS om_run_customer ON om_run (customer, created_at)",
        // an approved purchase. reserved: vc-mandate-svc allowed its closed mandate; due: the worker has something to do
        // (reserve, buy, or give the reservation back); lease_until: whoever carries it out holds it until then;
        // checked_at: when the exchange was last asked about it
        """
        CREATE TABLE IF NOT EXISTS om_order (
          id VARCHAR(36) PRIMARY KEY, customer VARCHAR(128) NOT NULL, doc TEXT NOT NULL, work TEXT NOT NULL, state VARCHAR(16) NOT NULL,
          reserved BOOLEAN NOT NULL, due BOOLEAN NOT NULL, lease_until BIGINT NOT NULL, checked_at BIGINT NOT NULL, created_at BIGINT NOT NULL)""",
        "CREATE INDEX IF NOT EXISTS om_order_customer ON om_order (customer, created_at)",
        "CREATE INDEX IF NOT EXISTS om_order_due ON om_order (due, lease_until)",
        """
        CREATE TABLE IF NOT EXISTS om_notice (
          id VARCHAR(36) PRIMARY KEY, customer VARCHAR(128) NOT NULL, text VARCHAR(200) NOT NULL, at BIGINT NOT NULL,
          seen BOOLEAN NOT NULL)""",
        "CREATE INDEX IF NOT EXISTS om_notice_customer ON om_notice (customer, at)",
        // every write is idempotent per customer and key: the same key with the same body returns the first answer
        """
        CREATE TABLE IF NOT EXISTS om_idem (
          customer VARCHAR(128) NOT NULL, idem_key VARCHAR(64) NOT NULL, op VARCHAR(80) NOT NULL, body_hash VARCHAR(43) NOT NULL,
          status INT NOT NULL, response TEXT NOT NULL, at BIGINT NOT NULL, PRIMARY KEY (customer, idem_key))""",
        // the operator's catalogue (one document); sample while it is the seeded one
        """
        CREATE TABLE IF NOT EXISTS om_catalogue (
          id INT PRIMARY KEY, doc TEXT NOT NULL, updated_at BIGINT NOT NULL)""",
        // a buying partner: the verifier's subject digest of the person (one person, one partner; no claim values are
        // kept), the exchange node, and a short lock while a mandate is being set up (one live mandate at a time)
        """
        CREATE TABLE IF NOT EXISTS om_partner (
          customer VARCHAR(128) PRIMARY KEY, kyc_digest VARCHAR(64) UNIQUE, kyc_claims VARCHAR(120) NOT NULL, kyc_at BIGINT NOT NULL,
          node_ref INT, creating_at BIGINT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS om_kyc_request (
          id VARCHAR(64) PRIMARY KEY, customer VARCHAR(128) NOT NULL, expires_at BIGINT NOT NULL)""",
        "CREATE INDEX IF NOT EXISTS om_kyc_request_customer ON om_kyc_request (customer)",
        // the partner's mandates (the exchange's id); doc holds the terms, the card and the card mandate at the agent PSP
        """
        CREATE TABLE IF NOT EXISTS om_partner_mandate (
          id BIGINT PRIMARY KEY, customer VARCHAR(128) NOT NULL, doc TEXT NOT NULL, state VARCHAR(16) NOT NULL, awards INT NOT NULL,
          yield_minor BIGINT NOT NULL, created_at BIGINT NOT NULL)""",
        "CREATE INDEX IF NOT EXISTS om_partner_mandate_customer ON om_partner_mandate (customer, created_at)",
        // an order a partner buys on their own phone (one partner at a time per order): WAITING, STARTED, ANSWERED (code and
        // reference say how; the exchange is told next) and SETTLED (it was). expires_at: no answer by then is an answer
        """
        CREATE TABLE IF NOT EXISTS om_purchase (
          id VARCHAR(36) PRIMARY KEY, order_id VARCHAR(36) NOT NULL, node_ref INT NOT NULL, customer VARCHAR(128) NOT NULL,
          amount BIGINT NOT NULL, state VARCHAR(10) NOT NULL, code CHAR(2), reference VARCHAR(64), expires_at BIGINT NOT NULL,
          created_at BIGINT NOT NULL, UNIQUE (order_id, node_ref))""",
        "CREATE INDEX IF NOT EXISTS om_purchase_customer ON om_purchase (customer, state)",
        """
        CREATE TABLE IF NOT EXISTS om_partner_event (
          id VARCHAR(36) PRIMARY KEY, customer VARCHAR(128) NOT NULL, text VARCHAR(200) NOT NULL, yield_minor BIGINT, at BIGINT NOT NULL)""",
        "CREATE INDEX IF NOT EXISTS om_partner_event_customer ON om_partner_event (customer, at)",
        // the card budget an event belongs to; null for the partner's own (their check) and for events from before it was kept
        "ALTER TABLE om_partner_event ADD COLUMN IF NOT EXISTS mandate_id BIGINT",
        "CREATE INDEX IF NOT EXISTS om_partner_event_mandate ON om_partner_event (mandate_id, at)",
        // a purchase sent to a store that pays for it: the random click id the store reports back; order_id: the agent's
        // own order it stands for, null when the shopper went to the store
        """
        CREATE TABLE IF NOT EXISTS om_referral (
          click VARCHAR(32) PRIMARY KEY, customer VARCHAR(128) NOT NULL, store VARCHAR(24) NOT NULL, network VARCHAR(24) NOT NULL,
          item VARCHAR(80) NOT NULL, order_id VARCHAR(36) UNIQUE, created_at BIGINT NOT NULL)""",
        "CREATE INDEX IF NOT EXISTS om_referral_customer ON om_referral (customer, created_at)",
        // the shopper's share of the commission, in percent, as it was agreed when they went (a later change isn't theirs)
        "ALTER TABLE om_referral ADD COLUMN IF NOT EXISTS cashback_pct INT NOT NULL DEFAULT 0",
        // what the network said about an order of that visit (a visit can bring several orders)
        """
        CREATE TABLE IF NOT EXISTS om_conversion (
          network VARCHAR(24) NOT NULL, order_ref VARCHAR(64) NOT NULL, click VARCHAR(32) NOT NULL, state VARCHAR(10) NOT NULL,
          sale_minor BIGINT NOT NULL, commission_minor BIGINT NOT NULL, updated_at BIGINT NOT NULL, PRIMARY KEY (network, order_ref))""",
        "CREATE INDEX IF NOT EXISTS om_conversion_click ON om_conversion (click)",
        // cashback, append only: an order's entries add up to the shopper's share of its commission while it is confirmed,
        // and to nothing otherwise. seq counts an order's entries under the lock on its om_conversion row
        """
        CREATE TABLE IF NOT EXISTS om_cashback (
          network VARCHAR(24) NOT NULL, order_ref VARCHAR(64) NOT NULL, seq INT NOT NULL, customer VARCHAR(128) NOT NULL,
          click VARCHAR(32) NOT NULL, kind VARCHAR(10) NOT NULL, amount_minor BIGINT NOT NULL, created_at BIGINT NOT NULL,
          PRIMARY KEY (network, order_ref, seq))""",
        "CREATE INDEX IF NOT EXISTS om_cashback_customer ON om_cashback (customer, created_at)",
        // cashback paid out: payee is the UPI ID, sealed; open_for is the customer while the withdrawal is on its way and
        // null after, so a shopper has one at a time
        """
        CREATE TABLE IF NOT EXISTS om_withdrawal (
          id VARCHAR(36) PRIMARY KEY, customer VARCHAR(128) NOT NULL, open_for VARCHAR(128) UNIQUE, payee TEXT NOT NULL, masked VARCHAR(48) NOT NULL,
          amount_minor BIGINT NOT NULL, state VARCHAR(8) NOT NULL, created_at BIGINT NOT NULL, next_at BIGINT NOT NULL)""",
        "CREATE INDEX IF NOT EXISTS om_withdrawal_customer ON om_withdrawal (customer, created_at)",
        "CREATE INDEX IF NOT EXISTS om_withdrawal_next ON om_withdrawal (state, next_at)",
        // household bills (ADR-043): doc holds the account number and the bank's token sealed; same: a keyed digest of the
        // account; asked: the digest of the state the bank's app brings back; next_at: when the agent looks again
        """
        CREATE TABLE IF NOT EXISTS om_bill (
          id VARCHAR(36) PRIMARY KEY, customer VARCHAR(128) NOT NULL, same VARCHAR(43) NOT NULL, doc TEXT NOT NULL,
          asked VARCHAR(43), lease_until BIGINT NOT NULL, next_at BIGINT NOT NULL, UNIQUE (customer, same))""",
        "CREATE INDEX IF NOT EXISTS om_bill_next ON om_bill (next_at)",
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
