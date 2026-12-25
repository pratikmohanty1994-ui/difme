package dev.difme.core.cmd.device;

import dev.difme.core.cmd.ledger.LedgerClient;
import dev.difme.core.common.LedgerAccounts;
import dev.difme.core.common.Uuid7;
import dev.difme.core.common.resilience.TxRetry;
import io.agroal.api.AgroalDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.logging.Log;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.rest.client.inject.RestClient;

/**
 * The money behind what a phone may spend offline (ADR-016, specs/tla/OfflineReserve.tla). It lies in a ledger account of
 * that account and phone, still the customer's, and the phone's payments are paid from there.
 *
 * <p>Always: a phone's rights plus what it spent and has not sent yet are never more than its reserve holds. So rights go
 * up only after the money has moved in, and money moves out only after the rights are gone: the phone gives them up in
 * its own wallet before it says so, and what a removed phone leaves goes back only when nothing it signed can arrive.
 */
@ApplicationScoped
public class OfflineReserve {
    /** The ledger, as far as a reserve needs it. */
    public interface Ledger {
        void openReserve(UUID account);
        /** @throws LedgerClient.LedgerRejected when it is refused for good; the same id again moves nothing twice */
        void move(UUID transferId, UUID debit, UUID credit, long amountMinor);
        /** What the account can still pay; 0 when there is no such account. */
        long available(UUID account);
    }

    /** The customer's request can't be met; {@code status} is the HTTP status for it. */
    private static String inr(long minor) {
        return "INR " + java.math.BigDecimal.valueOf(minor, 2).toPlainString();
    }

    public static final class Refused extends RuntimeException {
        public final int status;
        Refused(int status, String why) { super(why); this.status = status; }
    }

    /** What a phone holds in reserve, and for one that was removed, when the rest goes back. */
    public record Held(long amount, Instant released) {}

    /** What the bank answers a phone's wallet with. */
    public record Merged(byte[] changes, List<String> heads, boolean complete) {}

    private record Move(UUID id, UUID account, String device, String kind, long amount, String state) {}

    /** After the last moment a removed phone's payment is taken: one that was taken then has reached the ledger. */
    static final Duration SETTLED = Duration.ofHours(1);
    /** A wallet of some tens of thousands of payments. */
    static final int MAX_DOC = 8 << 20;

    @Inject AgroalDataSource db;
    @Inject Ledger ledger;
    @Inject @RestClient WalletReplicaClient engine;
    @Inject MeterRegistry metrics;
    @ConfigProperty(name = "difme.offline.max-per-phone-minor") long maxPerPhone;
    @ConfigProperty(name = "difme.offline.max-per-account-minor") long maxPerAccount;
    @ConfigProperty(name = "difme.offline.release-after") Duration releaseAfter;

    /** The ledger account that holds what this phone may spend. */
    public static UUID of(UUID account, String device) {
        return LedgerAccounts.idOf("offline/" + account + "/" + device);
    }

    /**
     * Sets money aside for a phone. Its rights follow at its next sync.
     *
     * @param id the customer's idempotency key (UUIDv7), also the ledger transfer's id
     * @return false when it is on its way but the ledger did not answer; the sweep finishes it
     */
    public boolean setAside(UUID id, UUID account, String device, long amount) {
        if (amount <= 0) throw new Refused(400, "amount_minor: more than nothing");
        Move move = tx(c -> {
            // the account's phones, locked: two requests at once can't both fit under the cap
            List<String> phones = query(c, "SELECT device_id, revoked_at FROM core.payment_device WHERE account_id = ? ORDER BY device_id FOR UPDATE",
                    r -> r.getTimestamp(2) == null ? r.getString(1) : "", account);
            Move before = first(c, "WHERE id = ?", id);
            if (before != null) {
                if (!before.equals(new Move(id, account, device, "SET_ASIDE", amount, before.state()))) throw new Refused(422, "this Idempotency-Key was used for something else");
                return before;
            }
            if (!phones.contains(device)) throw new Refused(404, "no such phone");
            // A move that is NEW may have reached the ledger already: then it counts twice here, which errs to the safe side.
            Map<String, Long> coming = sums(c, account, "kind = 'SET_ASIDE' AND state = 'NEW'");
            long phone = 0, all = 0;
            for (String d : query(c, "SELECT DISTINCT device_id FROM core.offline_move WHERE account_id = ?", r -> r.getString(1), account)) {
                long held = ledger.available(of(account, d)) + coming.getOrDefault(d, 0L);
                all += held;
                if (d.equals(device)) phone = held;
            }
            if (amount > maxPerPhone - phone) throw new Refused(409, "a phone may hold at most " + inr(maxPerPhone) + " for offline payments; this one holds " + inr(phone));
            if (amount > maxPerAccount - all) throw new Refused(409, "your phones may hold at most " + inr(maxPerAccount) + " together for offline payments; they hold " + inr(all));
            Move m = new Move(id, account, device, "SET_ASIDE", amount, "NEW");
            insert(c, m);
            return m;
        });
        String state = move.state();
        if (state.equals("NEW")) state = attempt(move);
        if (state.equals("REFUSED")) throw new Refused(409, "the account doesn't hold that much");
        return state.equals("DONE");
    }

    /**
     * Merges what a phone changed in its wallet into the bank's replica, with the rights its reserve stands for, and
     * takes back into the account what the phone gave up.
     *
     * @throws jakarta.ws.rs.WebApplicationException 422 when the phone changed something that is not its own
     */
    public Merged merge(UUID account, String device, byte[] changes, List<String> heads) {
        List<Move> back = new ArrayList<>();
        Merged merged = tx(c -> {
            back.clear();   // a retried transaction starts over
            byte[] doc = query(c, "SELECT doc FROM core.wallet_replica WHERE account_id = ? FOR UPDATE", r -> r.getBytes(1), account).stream().findFirst().orElse(null);
            Map<String, Long> grants = new TreeMap<>(Map.of(device, 0L));
            grants.putAll(sums(c, account, "kind = 'SET_ASIDE' AND state = 'DONE'"));
            sums(c, account, "kind = 'CLOSE' AND state <> 'REFUSED'").forEach((d, n) -> grants.merge(d, -n, Long::sum));
            WalletReplicaClient.Answer a = engine.replicate(new WalletReplicaClient.Request(account.toString(), "INR", doc, device, changes, heads, grants, ledger.available(account)));
            if (a.doc().length > MAX_DOC) throw new IllegalStateException("the wallet of " + account + " is too large");
            if (!Arrays.equals(doc, a.doc())) {
                update(c, "INSERT INTO core.wallet_replica (account_id, doc) VALUES (?, ?) ON CONFLICT (account_id) DO UPDATE SET doc = excluded.doc, updated_at = now()", account, a.doc());
            }
            Map<String, Long> taken = sums(c, account, "kind = 'BACK' AND state <> 'REFUSED'"), underway = sums(c, account, "kind = 'BACK' AND state = 'NEW'");
            a.given_back().forEach((d, total) -> {
                long due = total - taken.getOrDefault(d, 0L);
                if (due <= 0) return;
                // an honest phone gives back only what it holds; one that doesn't gets no more than there is
                long amount = Math.min(due, ledger.available(of(account, d)) - underway.getOrDefault(d, 0L));
                if (amount <= 0) return;
                Move m = new Move(newId(), account, d, "BACK", amount, "NEW");
                insert(c, m);
                back.add(m);
            });
            return new Merged(a.changes(), a.heads(), a.complete());
        });
        back.forEach(this::attempt);
        return merged;
    }

    /** What each phone of the account holds, removed ones included. */
    public Map<String, Held> held(UUID account) {
        Map<String, Held> out = new TreeMap<>();
        read(c -> query(c, "SELECT DISTINCT m.device_id, d.revoked_at FROM core.offline_move m JOIN core.payment_device d USING (account_id, device_id) WHERE m.account_id = ?", r -> {
            long amount = ledger.available(of(account, r.getString(1)));
            Instant removed = r.getTimestamp(2) == null ? null : r.getTimestamp(2).toInstant();
            return out.put(r.getString(1), new Held(amount, removed == null ? null : removed.plus(releaseAfter).plus(SETTLED)));
        }, account));
        return out;
    }

    /** Finishes the moves that a crash or an outage left open, then pays back what removed phones leave behind. */
    @Scheduled(every = "${difme.offline.sweep-every:30s}", delayed = "20s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void sweep() {
        read(c -> moves(c, "WHERE state = 'NEW' AND created_at < now() - interval '10 seconds' ORDER BY created_at LIMIT 100")).forEach(this::attempt);
        record Phone(UUID account, String device) {}
        // only phones that ever held something; one that is paid back drops out by its last move being a CLOSE
        List<Phone> gone = read(c -> query(c, "SELECT d.account_id, d.device_id FROM core.payment_device d WHERE d.revoked_at < now() - make_interval(secs => ?) "
                + "AND (SELECT m.kind FROM core.offline_move m WHERE m.account_id = d.account_id AND m.device_id = d.device_id AND m.state <> 'REFUSED' ORDER BY m.created_at DESC, m.id DESC LIMIT 1) <> 'CLOSE' LIMIT 100",
                r -> new Phone(r.getObject(1, UUID.class), r.getString(2)), wait_()));
        for (Phone p : gone) {
            try {
                Move m = close(p.account(), p.device());
                if (m != null) attempt(m);
            } catch (RuntimeException e) {
                Log.warnf("the reserve of a removed phone waits for the next sweep: %s", e.toString());
            }
        }
    }

    private Move close(UUID account, String device) {
        return tx(c -> {
            // still removed, and long enough: linking it again meanwhile changes this row
            if (query(c, "SELECT 1 FROM core.payment_device WHERE account_id = ? AND device_id = ? AND revoked_at < now() - make_interval(secs => ?) FOR UPDATE",
                    r -> 1, account, device, wait_()).isEmpty()) return null;
            UUID reserve = of(account, device);
            if (first(c, "WHERE account_id = ? AND device_id = ? AND state = 'NEW'", account, device) != null) return null;
            if (!query(c, "SELECT 1 FROM core.payment WHERE source_account_id = ? AND status = 'ACCEPTED' LIMIT 1", r -> 1, reserve).isEmpty()) return null;
            Move m = new Move(newId(), account, device, "CLOSE", ledger.available(reserve), "NEW");
            insert(c, m);
            return m;
        });
    }

    private double wait_() { return releaseAfter.plus(SETTLED).toSeconds(); }

    /** @return the move's state after this; NEW when the ledger or the database did not answer */
    private String attempt(Move m) {
        UUID reserve = of(m.account(), m.device());
        String state = "DONE";
        try {
            if (m.kind().equals("SET_ASIDE")) {
                ledger.openReserve(reserve);
                ledger.move(m.id(), m.account(), reserve, m.amount());
            } else {
                if (m.amount() > 0) ledger.move(m.id(), reserve, m.account(), m.amount());
            }
        } catch (LedgerClient.LedgerRejected e) {
            state = "REFUSED";
        } catch (RuntimeException e) {
            Log.warnf("offline move %s waits for the next sweep: %s", m.id(), e.toString());
            return "NEW";
        }
        String result = state;
        try {
            tx(c -> update(c, "UPDATE core.offline_move SET state = ? WHERE id = ? AND state = 'NEW'", result, m.id()));
        } catch (RuntimeException e) {
            Log.warnf("offline move %s is made but not marked: %s", m.id(), e.toString());
            return "NEW";
        }
        metrics.counter("difme_offline_moves_total", "kind", m.kind(), "state", state).increment();
        return state;
    }

    private static UUID newId() { return Uuid7.of(Instant.now(), ThreadLocalRandom.current()); }

    // ── SQL ──────────────────────────────────────────────────────────────────────────────────────────────────────

    private interface Work<T> { T with(Connection c) throws SQLException; }

    private interface Row<T> { T read(ResultSet r) throws SQLException; }

    private <T> T tx(Work<T> work) {
        return TxRetry.run(() -> {
            try (Connection c = db.getConnection()) {
                c.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
                c.setAutoCommit(false);
                try {
                    T out = work.with(c);
                    c.commit();
                    return out;
                } catch (Throwable e) {
                    c.rollback();
                    throw e;
                } finally {
                    c.setAutoCommit(true);
                }
            }
        });
    }

    /** Only looks: read-only, because a serializable statement that may write locks the rows it reads. */
    private <T> T read(Work<T> work) {
        try (Connection c = db.getConnection()) {
            c.setReadOnly(true);
            try {
                return work.with(c);
            } finally {
                c.setReadOnly(false);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static <T> List<T> query(Connection c, String sql, Row<T> row, Object... args) throws SQLException {
        try (PreparedStatement q = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) q.setObject(i + 1, args[i]);
            List<T> out = new ArrayList<>();
            try (ResultSet r = q.executeQuery()) {
                while (r.next()) out.add(row.read(r));
            }
            return out;
        }
    }

    private static int update(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement q = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) q.setObject(i + 1, args[i]);
            return q.executeUpdate();
        }
    }

    private static List<Move> moves(Connection c, String where, Object... args) throws SQLException {
        return query(c, "SELECT id, account_id, device_id, kind, amount, state FROM core.offline_move " + where,
                r -> new Move(r.getObject(1, UUID.class), r.getObject(2, UUID.class), r.getString(3), r.getString(4), r.getLong(5), r.getString(6)), args);
    }

    private static Move first(Connection c, String where, Object... args) throws SQLException {
        return moves(c, where + " LIMIT 1", args).stream().findFirst().orElse(null);
    }

    /** Per phone of the account, the moves that match, added up. */
    private static Map<String, Long> sums(Connection c, UUID account, String which) throws SQLException {
        Map<String, Long> out = new TreeMap<>();
        query(c, "SELECT device_id, sum(amount)::bigint FROM core.offline_move WHERE account_id = ? AND " + which + " GROUP BY device_id",
                r -> out.put(r.getString(1), r.getLong(2)), account);
        return out;
    }

    private static void insert(Connection c, Move m) {
        try {
            update(c, "INSERT INTO core.offline_move (id, account_id, device_id, kind, amount) VALUES (?, ?, ?, ?, ?)", m.id(), m.account(), m.device(), m.kind(), m.amount());
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
