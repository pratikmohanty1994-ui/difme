package dev.difme.offermate.store;

import dev.difme.offermate.agent.Bills;
import dev.difme.offermate.agent.Model.Cashback;
import dev.difme.offermate.agent.Model.CashbackEntry;
import dev.difme.offermate.agent.Model.Withdrawal;
import dev.difme.offermate.agent.Problem;
import dev.difme.offermate.jose.Jose;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Every read and write of OfferMate's tables. Anything a shopper owns is read by (customer, id), never by id alone,
 * so another customer's id finds nothing: the API answers 404 for it as for an id that does not exist.
 */
public final class Store {
    private final Db db;

    public Store(Db db) {
        this.db = db;
    }

    // ---- customers -------------------------------------------------------------------------------------------------

    public record Customer(String sub, String name, String phoneMasked) {}

    /** The customer, created on first sight; a newer masked phone from the edge replaces the stored one. */
    public Customer customer(String sub, String phoneMasked, long now) {
        return db.tx(c -> {
            Customer found = findCustomer(c, sub);
            if (found == null) {
                try (PreparedStatement p = c.prepareStatement("INSERT INTO om_customer (sub, name, phone_masked, created_at) VALUES (?,?,?,?)")) {
                    p.setString(1, sub);
                    p.setString(2, "");
                    p.setString(3, phoneMasked == null ? "" : phoneMasked);
                    p.setLong(4, now);
                    p.executeUpdate();
                } catch (SQLException e) {
                    if (!Db.duplicate(e)) throw e;
                    c.rollback();                               // created meanwhile by a concurrent first request
                }
                found = findCustomer(c, sub);
            } else if (phoneMasked != null && !phoneMasked.equals(found.phoneMasked())) {
                update(c, "UPDATE om_customer SET phone_masked = ? WHERE sub = ?", phoneMasked, sub);
                found = new Customer(sub, found.name(), phoneMasked);
            }
            return found;
        });
    }

    public void setName(String sub, String name) {
        db.tx(c -> update(c, "UPDATE om_customer SET name = ? WHERE sub = ?", name, sub));
    }

    private static Customer findCustomer(Connection c, String sub) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT name, phone_masked FROM om_customer WHERE sub = ?")) {
            p.setString(1, sub);
            try (ResultSet r = p.executeQuery()) {
                return r.next() ? new Customer(sub, r.getString(1), r.getString(2)) : null;
            }
        }
    }

    // ---- addresses -------------------------------------------------------------------------------------------------

    public record SealedAddress(String id, String sealed, boolean isDefault) {}

    public List<SealedAddress> addresses(String sub) {
        return db.tx(c -> {
            List<SealedAddress> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement("SELECT id, sealed, is_default FROM om_address WHERE customer = ? ORDER BY created_at, id")) {
                p.setString(1, sub);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) out.add(new SealedAddress(r.getString(1), r.getString(2), r.getBoolean(3)));
                }
            }
            return out;
        });
    }

    public Optional<SealedAddress> address(String sub, String id) {
        return addresses(sub).stream().filter(a -> a.id().equals(id)).findFirst();
    }

    /** Adds an address (the first is the default); false when the customer already has {@code max}. */
    public boolean addAddress(String sub, String id, String sealed, int max, long now) {
        return db.tx(c -> {
            long n = count(c, "SELECT COUNT(*) FROM om_address WHERE customer = ?", sub);
            if (n >= max) return false;
            try (PreparedStatement p = c.prepareStatement("INSERT INTO om_address (id, customer, sealed, is_default, created_at) VALUES (?,?,?,?,?)")) {
                p.setString(1, id);
                p.setString(2, sub);
                p.setString(3, sealed);
                p.setBoolean(4, n == 0);
                p.setLong(5, now);
                p.executeUpdate();
            }
            return true;
        });
    }

    /** Removes an address; when it was the default, the oldest remaining one becomes the default. */
    public boolean removeAddress(String sub, String id) {
        return db.tx(c -> {
            if (update(c, "DELETE FROM om_address WHERE customer = ? AND id = ?", sub, id) == 0) return false;
            if (count(c, "SELECT COUNT(*) FROM om_address WHERE customer = ? AND is_default = TRUE", sub) == 0) {
                try (PreparedStatement p = c.prepareStatement("SELECT id FROM om_address WHERE customer = ? ORDER BY created_at, id")) {
                    p.setString(1, sub);
                    try (ResultSet r = p.executeQuery()) {
                        if (r.next()) update(c, "UPDATE om_address SET is_default = TRUE WHERE id = ?", r.getString(1));
                    }
                }
            }
            return true;
        });
    }

    public boolean makeDefault(String sub, String id) {
        return db.tx(c -> {
            if (count(c, "SELECT COUNT(*) FROM om_address WHERE customer = ? AND id = ?", sub, id) == 0) return false;
            update(c, "UPDATE om_address SET is_default = (id = ?) WHERE customer = ?", id, sub);
            return true;
        });
    }

    // ---- cards ---------------------------------------------------------------------------------------------------

    /** An enrolled card: the agent PSP's reference, its bank, network, BIN (first six digits) and last four; never the number. */
    public record Card(String ref, String bank, String network, String bin, String last4) {}

    public List<Card> cards(String sub) {
        return db.tx(c -> {
            List<Card> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement("SELECT ref, bank, network, bin, last4 FROM om_card WHERE customer = ? ORDER BY created_at, ref")) {
                p.setString(1, sub);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) out.add(new Card(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5)));
                }
            }
            return out;
        });
    }

    /** Adds the card once (the same enrolment read twice adds nothing); true when this call added it. */
    public boolean addCard(String sub, Card card, long now) {
        return db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("INSERT INTO om_card (ref, customer, bank, network, bin, last4, created_at) VALUES (?,?,?,?,?,?,?)")) {
                p.setString(1, card.ref());
                p.setString(2, sub);
                p.setString(3, card.bank());
                p.setString(4, card.network());
                p.setString(5, card.bin());
                p.setString(6, card.last4());
                p.setLong(7, now);
                return p.executeUpdate() == 1;
            } catch (SQLException e) {
                if (!Db.duplicate(e)) throw e;
                c.rollback();                                   // added meanwhile by a concurrent read of the same page
                return false;
            }
        });
    }

    public boolean removeCard(String sub, String ref) {
        return db.tx(c -> update(c, "DELETE FROM om_card WHERE customer = ? AND ref = ?", sub, ref) == 1);
    }

    /** A card page the agent PSP opened for the shopper, read until it gives a card or expires. */
    public record Enrolment(String id, long expiresAt) {}

    public void addEnrolment(String sub, String id, long now, long expiresAt) {
        db.tx(c -> update(c, "INSERT INTO om_card_enrolment (id, customer, created_at, expires_at) VALUES (?,?,?,?)", id, sub, now, expiresAt));
    }

    public List<Enrolment> enrolments(String sub) {
        return db.tx(c -> {
            List<Enrolment> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement("SELECT id, expires_at FROM om_card_enrolment WHERE customer = ? ORDER BY created_at, id")) {
                p.setString(1, sub);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) out.add(new Enrolment(r.getString(1), r.getLong(2)));
                }
            }
            return out;
        });
    }

    public void removeEnrolment(String sub, String id) {
        db.tx(c -> update(c, "DELETE FROM om_card_enrolment WHERE customer = ? AND id = ?", sub, id));
    }

    // ---- allowances ------------------------------------------------------------------------------------------------

    public record AllowanceRow(String mandateId, String state, String mandate, String digest, long perOrder, long monthly, long expiresAt,
                               long createdAt) {}

    private static final String ALLOWANCE = "SELECT mandate_id, state, mandate, digest, per_order, monthly, expires_at, created_at FROM om_allowance ";

    /** Keeps a draft for the device to sign; drafts older than a day are dropped as new ones come. */
    public void draft(String sub, AllowanceRow a) {
        db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("DELETE FROM om_allowance WHERE customer = ? AND state = 'DRAFT' AND created_at < ?")) {
                p.setString(1, sub);
                p.setLong(2, a.createdAt() - 86_400_000L);
                p.executeUpdate();
            }
            try (PreparedStatement p = c.prepareStatement("""
                    INSERT INTO om_allowance (mandate_id, customer, state, mandate, digest, per_order, monthly, expires_at, created_at)
                    VALUES (?,?,?,?,?,?,?,?,?)""")) {
                p.setString(1, a.mandateId());
                p.setString(2, sub);
                p.setString(3, "DRAFT");
                p.setString(4, a.mandate());
                p.setString(5, a.digest());
                p.setLong(6, a.perOrder());
                p.setLong(7, a.monthly());
                p.setLong(8, a.expiresAt());
                p.setLong(9, a.createdAt());
                return p.executeUpdate();
            }
        });
    }

    public Optional<AllowanceRow> allowance(String sub, String mandateId) {
        return db.tx(c -> Optional.ofNullable(oneAllowance(c, ALLOWANCE + "WHERE customer = ? AND mandate_id = ?", sub, mandateId)));
    }

    /** The newest registered allowance (active, revoked or past its expiry), if any. */
    public Optional<AllowanceRow> latestAllowance(String sub) {
        return db.tx(c -> Optional.ofNullable(oneAllowance(c, ALLOWANCE + "WHERE customer = ? AND state <> 'DRAFT' ORDER BY created_at DESC, mandate_id DESC", sub)));
    }

    /** The customer's registered allowances, newest first. */
    public List<AllowanceRow> allowances(String sub, int most) {
        return db.tx(c -> {
            List<AllowanceRow> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement(ALLOWANCE + "WHERE customer = ? AND state <> 'DRAFT' ORDER BY created_at DESC, mandate_id DESC LIMIT ?")) {
                p.setString(1, sub);
                p.setInt(2, most);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) out.add(allowanceRow(r));
                }
            }
            return out;
        });
    }

    /** Moves an allowance from one state to another and notes it as {@code event}; false when it was not in {@code from} (raced, or not the customer's). */
    public boolean moveAllowance(String sub, String mandateId, String from, String to, String event, long at) {
        return db.tx(c -> {
            if (update(c, "UPDATE om_allowance SET state = ? WHERE customer = ? AND mandate_id = ? AND state = ?", to, sub, mandateId, from) != 1) return false;
            noteEvent(c, mandateId, event, at);
            return true;
        });
    }

    public record AllowanceEvent(long atMs, String kind) {}

    public void allowanceEvent(String mandateId, String kind, long at) {
        db.tx(c -> {
            noteEvent(c, mandateId, kind, at);
            return null;
        });
    }

    private static void noteEvent(Connection c, String mandateId, String kind, long at) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("""
                INSERT INTO om_allowance_event (mandate_id, at, kind)
                SELECT ?, ?, ? WHERE NOT EXISTS (SELECT 1 FROM om_allowance_event WHERE mandate_id = ? AND at = ? AND kind = ?)""")) {
            p.setString(1, mandateId);
            p.setLong(2, at);
            p.setString(3, kind);
            p.setString(4, mandateId);
            p.setLong(5, at);
            p.setString(6, kind);
            p.executeUpdate();
        }
    }

    /** What happened to an allowance, oldest first. */
    public List<AllowanceEvent> allowanceEvents(String mandateId) {
        return db.tx(c -> {
            List<AllowanceEvent> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement("SELECT at, kind FROM om_allowance_event WHERE mandate_id = ? ORDER BY at, CASE WHEN kind = 'SIGNED' THEN 0 ELSE 1 END, kind")) {
                p.setString(1, mandateId);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) out.add(new AllowanceEvent(r.getLong(1), r.getString(2)));
                }
            }
            return out;
        });
    }

    public record Ending(String customer, String mandateId, long expiresAt) {}

    /** The allowances still in force that end by {@code before} and whose shopper was not told yet. */
    public List<Ending> endingAllowances(long now, long before, int most) {
        return db.tx(c -> {
            List<Ending> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement("""
                    SELECT customer, mandate_id, expires_at FROM om_allowance a WHERE state IN ('ACTIVE', 'PAUSED') AND expires_at > ? AND expires_at <= ?
                      AND NOT EXISTS (SELECT 1 FROM om_allowance_event e WHERE e.mandate_id = a.mandate_id AND e.kind = 'REMINDED')
                    ORDER BY expires_at LIMIT ?""")) {
                p.setLong(1, now);
                p.setLong(2, before);
                p.setInt(3, most);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) out.add(new Ending(r.getString(1), r.getString(2), r.getLong(3)));
                }
            }
            return out;
        });
    }

    private static AllowanceRow oneAllowance(Connection c, String sql, String... args) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) p.setString(i + 1, args[i]);
            try (ResultSet r = p.executeQuery()) {
                return r.next() ? allowanceRow(r) : null;
            }
        }
    }

    private static AllowanceRow allowanceRow(ResultSet r) throws SQLException {
        return new AllowanceRow(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getLong(5), r.getLong(6), r.getLong(7), r.getLong(8));
    }

    /** The customer's orders since {@code from}, newest first, each with what it holds of {@code allowanceId}; those under another are left out. */
    public List<OrderRow> ordersUnder(String sub, String allowanceId, long from, int most) {
        return db.tx(c -> {
            List<OrderRow> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement(ORDER + "WHERE customer = ? AND created_at >= ? ORDER BY created_at DESC")) {
                p.setString(1, sub);
                p.setLong(2, from);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next() && out.size() < most) if (Work.read(r.getString(4)).allowanceId().equals(allowanceId))
                        out.add(new OrderRow(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getBoolean(6), r.getLong(7), r.getLong(8)));
                }
            }
            return out;
        });
    }

    /** What an allowance lets the agent buy on its own, as JSON; empty for one whose every purchase the shopper approves. */
    public Optional<String> budget(String mandateId) {
        return db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT doc FROM om_budget WHERE mandate_id = ?")) {
                p.setString(1, mandateId);
                try (ResultSet r = p.executeQuery()) {
                    return r.next() ? Optional.of(r.getString(1)) : Optional.empty();
                }
            }
        });
    }

    public void addBudget(String mandateId, String doc) {
        db.tx(c -> update(c, "INSERT INTO om_budget (mandate_id, doc) VALUES (?,?)", mandateId, doc));
    }

    /** Replaces a budget's record if it is still {@code from}. */
    public boolean moveBudget(String mandateId, String from, String to) {
        return db.tx(c -> update(c, "UPDATE om_budget SET doc = ? WHERE mandate_id = ? AND doc = ?", to, mandateId, from) == 1);
    }

    // ---- runs ----------------------------------------------------------------------------------------------------

    public record AutoRun(String id, String customer) {}

    /** The agent carries this run on by itself, looked at first at {@code next} and given up at {@code dropAt}. */
    public void addAutoRun(String sub, String id, long next, long dropAt) {
        db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("INSERT INTO om_run_auto (run_id, customer, lease_until, drop_at) VALUES (?,?,?,?)")) {
                p.setString(1, id);
                p.setString(2, sub);
                p.setLong(3, next);
                p.setLong(4, dropAt);
                return p.executeUpdate();
            }
        });
    }

    public void endAutoRun(String id) {
        db.tx(c -> update(c, "DELETE FROM om_run_auto WHERE run_id = ?", id));
    }

    /** How many requests the agent is carrying on for this shopper. */
    public int autoRuns(String sub) {
        return db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT COUNT(*) FROM om_run_auto WHERE customer = ?")) {
                p.setString(1, sub);
                try (ResultSet r = p.executeQuery()) {
                    r.next();
                    return r.getInt(1);
                }
            }
        });
    }

    /** Runs the agent has to look at now and nobody holds, the longest waiting first; those past their time are dropped. */
    public List<AutoRun> dueAutoRuns(long now, int limit) {
        return db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("DELETE FROM om_run_auto WHERE drop_at < ?")) {
                p.setLong(1, now);
                p.executeUpdate();
            }
            List<AutoRun> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement("SELECT run_id, customer FROM om_run_auto WHERE lease_until < ? ORDER BY lease_until LIMIT ?")) {
                p.setLong(1, now);
                p.setInt(2, limit);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) out.add(new AutoRun(r.getString(1), r.getString(2)));
                }
            }
            return out;
        });
    }

    /** Takes a run for {@code LEASE_MS}; false when it is held, not due yet, or no longer the agent's to carry on. */
    public boolean leaseAutoRun(String id, long now) {
        return db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("UPDATE om_run_auto SET lease_until = ? WHERE run_id = ? AND lease_until < ?")) {
                p.setLong(1, now + LEASE_MS);
                p.setString(2, id);
                p.setLong(3, now);
                return p.executeUpdate() == 1;
            }
        });
    }

    /** Gives a run back, to be looked at again at {@code next} (0: at the next pass). */
    public void unleaseAutoRun(String id, long next) {
        db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("UPDATE om_run_auto SET lease_until = ? WHERE run_id = ?")) {
                p.setLong(1, next);
                p.setString(2, id);
                return p.executeUpdate();
            }
        });
    }

    /** The shopper settled what a run was held back for until {@code heldUntil}: it is due now. A lease someone holds stays theirs. */
    public void autoRunDue(String id, long heldUntil) {
        db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("UPDATE om_run_auto SET lease_until = 0 WHERE run_id = ? AND lease_until = ?")) {
                p.setString(1, id);
                p.setLong(2, heldUntil);
                return p.executeUpdate();
            }
        });
    }

    public record Versioned(String doc, int version) {}

    public void insertRun(String sub, String id, String doc, long now) {
        db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("INSERT INTO om_run (id, customer, doc, version, created_at) VALUES (?,?,?,0,?)")) {
                p.setString(1, id);
                p.setString(2, sub);
                p.setString(3, doc);
                p.setLong(4, now);
                return p.executeUpdate();
            }
        });
    }

    public Optional<Versioned> run(String sub, String id) {
        return db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT doc, version FROM om_run WHERE customer = ? AND id = ?")) {
                p.setString(1, sub);
                p.setString(2, id);
                try (ResultSet r = p.executeQuery()) {
                    return r.next() ? Optional.of(new Versioned(r.getString(1), r.getInt(2))) : Optional.empty();
                }
            }
        });
    }

    /** Replaces a run if nobody moved it since {@code version} was read. */
    public boolean updateRun(String sub, String id, String doc, int version) {
        return db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("UPDATE om_run SET doc = ?, version = version + 1 WHERE customer = ? AND id = ? AND version = ?")) {
                p.setString(1, doc);
                p.setString(2, sub);
                p.setString(3, id);
                p.setInt(4, version);
                return p.executeUpdate() == 1;
            }
        });
    }

    /** The latest runs, then older ones the agent still carries on (one that waits for a price is never lost from view). */
    public List<String> runIds(String sub, int limit) {
        List<String> out = ids("SELECT id FROM om_run WHERE customer = ? ORDER BY created_at DESC, id DESC", sub, limit);
        for (String id : ids("SELECT run_id FROM om_run_auto WHERE customer = ? ORDER BY run_id DESC", sub, limit)) if (!out.contains(id)) out.add(id);
        return out;
    }

    // ---- orders --------------------------------------------------------------------------------------------------

    public record OrderRow(String id, String customer, String doc, String work, String state, boolean reserved, long checkedAt, long createdAt) {}

    private static final String ORDER = "SELECT id, customer, doc, work, state, reserved, checked_at, created_at FROM om_order ";

    /** An approved order, not yet reserved against the allowance (the worker retries the reservation if it is left so). */
    public void insertOrder(String sub, String id, String doc, String work, String state, long now) {
        db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("""
                    INSERT INTO om_order (id, customer, doc, work, state, reserved, due, lease_until, checked_at, created_at)
                    VALUES (?,?,?,?,?,FALSE,TRUE,?,0,?)""")) {
                p.setString(1, id);
                p.setString(2, sub);
                p.setString(3, doc);
                p.setString(4, work);
                p.setString(5, state);
                p.setLong(6, now + LEASE_MS);                // the approving request carries it out first
                p.setLong(7, now);
                return p.executeUpdate();
            }
        });
    }

    /** How long a worker (or the approving request) holds an order it is carrying out. */
    public static final long LEASE_MS = 120_000;

    public void deleteOrder(String id) {
        db.tx(c -> update(c, "DELETE FROM om_order WHERE id = ? AND reserved = FALSE", id));
    }

    public void saveOrder(String id, String doc, String work, String state, boolean reserved, boolean due, long checkedAt) {
        db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("UPDATE om_order SET doc = ?, work = ?, state = ?, reserved = ?, due = ?, checked_at = ? WHERE id = ?")) {
                p.setString(1, doc);
                p.setString(2, work);
                p.setString(3, state);
                p.setBoolean(4, reserved);
                p.setBoolean(5, due);
                p.setLong(6, checkedAt);
                p.setString(7, id);
                return p.executeUpdate();
            }
        });
    }

    /** A shopper's order: shown from the moment they approve it, reserved against the allowance or still being checked. */
    public Optional<OrderRow> order(String sub, String id) {
        return db.tx(c -> Optional.ofNullable(oneOrder(c, ORDER + "WHERE customer = ? AND id = ?", sub, id)));
    }

    public Optional<OrderRow> orderForWork(String id) {
        return db.tx(c -> Optional.ofNullable(oneOrder(c, ORDER + "WHERE id = ?", id)));
    }

    public List<String> orderIds(String sub, int limit) {
        return ids("SELECT id FROM om_order WHERE customer = ? ORDER BY created_at DESC, id DESC", sub, limit);
    }

    /**
     * Orders the worker has something to do for (reserve, buy, give a reservation back) and nobody holds. One a partner is
     * buying on their phone is left alone until they answer or their time is over.
     */
    public List<String> dueOrders(long now, int limit) {
        return db.tx(c -> {
            List<String> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement("""
                    SELECT id FROM om_order WHERE due = TRUE AND lease_until < ? AND NOT EXISTS (
                      SELECT 1 FROM om_purchase t WHERE t.order_id = om_order.id AND t.state IN ('WAITING', 'STARTED') AND t.expires_at >= ?)
                    ORDER BY created_at LIMIT ?""")) {
                p.setLong(1, now);
                p.setLong(2, now);
                p.setInt(3, limit);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) out.add(r.getString(1));
                }
            }
            return out;
        });
    }

    /** Takes an order for {@code LEASE_MS}; false when another worker holds it. */
    public boolean lease(String id, long now) {
        return db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("UPDATE om_order SET lease_until = ? WHERE id = ? AND lease_until < ?")) {
                p.setLong(1, now + LEASE_MS);
                p.setString(2, id);
                p.setLong(3, now);
                return p.executeUpdate() == 1;
            }
        });
    }

    public void unlease(String id) {
        db.tx(c -> update(c, "UPDATE om_order SET lease_until = 0 WHERE id = ?", id));
    }

    /** What the allowance has reserved since {@code fromMs}: orders reserved and not failed or fully returned. */
    public long reservedSince(String sub, String allowanceId, long fromMs) {
        return held(sub, allowanceId, fromMs).stream().mapToLong(Long::longValue).sum();
    }

    public int purchasesSince(String sub, String allowanceId, long fromMs) {
        return held(sub, allowanceId, fromMs).size();
    }

    /** What each order since then holds of the allowance; one whose reservation was given back is not in it. */
    private List<Long> held(String sub, String allowanceId, long fromMs) {
        return db.tx(c -> {
            List<Long> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement("SELECT work FROM om_order WHERE customer = ? AND reserved = TRUE AND created_at >= ?")) {
                p.setString(1, sub);
                p.setLong(2, fromMs);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) {
                        long amount = Work.read(r.getString(1)).heldAgainst(allowanceId);
                        if (amount > 0) out.add(amount);
                    }
                }
            }
            return out;
        });
    }

    private static OrderRow oneOrder(Connection c, String sql, String... args) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) p.setString(i + 1, args[i]);
            try (ResultSet r = p.executeQuery()) {
                if (!r.next()) return null;
                return new OrderRow(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getBoolean(6), r.getLong(7), r.getLong(8));
            }
        }
    }

    // ---- notices -------------------------------------------------------------------------------------------------

    public record NoticeRow(String id, String text, long at, boolean seen) {}

    public void notice(String sub, String id, String text, long at) {
        db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("INSERT INTO om_notice (id, customer, text, at, seen) VALUES (?,?,?,?,FALSE)")) {
                p.setString(1, id);
                p.setString(2, sub);
                p.setString(3, text.length() > 200 ? text.substring(0, 199) + "…" : text);
                p.setLong(4, at);
                return p.executeUpdate();
            }
        });
    }

    /** The newest notices, or only those after {@code afterAt} (the stream). */
    public List<NoticeRow> notices(String sub, long afterAt, int limit) {
        return db.tx(c -> {
            List<NoticeRow> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement("SELECT id, text, at, seen FROM om_notice WHERE customer = ? AND at > ? ORDER BY at DESC, id DESC LIMIT ?")) {
                p.setString(1, sub);
                p.setLong(2, afterAt);
                p.setInt(3, limit);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) out.add(new NoticeRow(r.getString(1), r.getString(2), r.getLong(3), r.getBoolean(4)));
                }
            }
            return out;
        });
    }

    public void readNotices(String sub) {
        db.tx(c -> update(c, "UPDATE om_notice SET seen = TRUE WHERE customer = ? AND seen = FALSE", sub));
    }

    // ---- idempotency ---------------------------------------------------------------------------------------------

    /** status 0: the first request with this key is still being answered. */
    public record Idem(String op, String bodyHash, int status, String response) {}

    /** Claims {@code key} for this request; empty when claimed, else what was recorded for it. */
    public Optional<Idem> claim(String sub, String key, String op, String bodyHash, long now) {
        return db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("INSERT INTO om_idem (customer, idem_key, op, body_hash, status, response, at) VALUES (?,?,?,?,0,'',?)")) {
                p.setString(1, sub);
                p.setString(2, key);
                p.setString(3, op);
                p.setString(4, bodyHash);
                p.setLong(5, now);
                p.executeUpdate();
                return Optional.empty();
            } catch (SQLException e) {
                if (!Db.duplicate(e)) throw e;
                c.rollback();
            }
            try (PreparedStatement p = c.prepareStatement("SELECT op, body_hash, status, response FROM om_idem WHERE customer = ? AND idem_key = ?")) {
                p.setString(1, sub);
                p.setString(2, key);
                try (ResultSet r = p.executeQuery()) {
                    if (!r.next()) throw new SQLException("idempotency key vanished", "40001");
                    return Optional.of(new Idem(r.getString(1), r.getString(2), r.getInt(3), r.getString(4)));
                }
            }
        });
    }

    public void answer(String sub, String key, int status, String response) {
        db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("UPDATE om_idem SET status = ?, response = ? WHERE customer = ? AND idem_key = ?")) {
                p.setInt(1, status);
                p.setString(2, response);
                p.setString(3, sub);
                p.setString(4, key);
                return p.executeUpdate();
            }
        });
    }

    /** A request that failed without an answer worth keeping (5xx): the same key may be tried again. */
    public void release(String sub, String key) {
        db.tx(c -> update(c, "DELETE FROM om_idem WHERE customer = ? AND idem_key = ? AND status = 0", sub, key));
    }

    // ---- referrals (ADR-046) ---------------------------------------------------------------------------------------

    /** Keeps a visit and returns its click id; an agent's order that has one already keeps it. */
    public String addReferral(String click, String sub, String store, String network, String item, String orderId, int cashbackPct, long now) {
        return db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("INSERT INTO om_referral (click, customer, store, network, item, order_id, created_at, cashback_pct) VALUES (?,?,?,?,?,?,?,?)")) {
                p.setString(1, click);
                p.setString(2, sub);
                p.setString(3, store);
                p.setString(4, network);
                p.setString(5, item.length() > 80 ? item.substring(0, 80) : item);
                p.setString(6, orderId);
                p.setLong(7, now);
                p.setInt(8, cashbackPct);
                p.executeUpdate();
                return click;
            } catch (SQLException e) {
                if (orderId == null || !Db.duplicate(e)) throw e;
                c.rollback();
            }
            try (PreparedStatement p = c.prepareStatement("SELECT click FROM om_referral WHERE order_id = ?")) {
                p.setString(1, orderId);
                try (ResultSet r = p.executeQuery()) {
                    if (!r.next()) throw new SQLException("referral vanished", "40001");
                    return r.getString(1);
                }
            }
        });
    }

    public record Conversion(String network, String orderRef, String click, String state, long saleMinor, long commissionMinor) {}

    /**
     * Records a network's report and returns the order's state now; empty when the click isn't one sent to this network, or
     * the order was reported for another click. Pending becomes confirmed or rejected, confirmed may still be rejected
     * (a late return), rejected is final. The shopper's cashback follows in the same transaction.
     */
    public Optional<String> reportConversion(Conversion v, long now) {
        return db.tx(c -> {
            if (count(c, "SELECT COUNT(*) FROM om_referral WHERE click = ? AND network = ?", v.click(), v.network()) == 0) return Optional.empty();
            try (PreparedStatement p = c.prepareStatement(
                    "INSERT INTO om_conversion (network, order_ref, click, state, sale_minor, commission_minor, updated_at) VALUES (?,?,?,?,?,?,?)")) {
                p.setString(1, v.network());
                p.setString(2, v.orderRef());
                p.setString(3, v.click());
                p.setString(4, v.state());
                p.setLong(5, v.saleMinor());
                p.setLong(6, v.commissionMinor());
                p.setLong(7, now);
                p.executeUpdate();
                settleCashback(c, v, now);
                return Optional.of(v.state());
            } catch (SQLException e) {
                if (!Db.duplicate(e)) throw e;
                c.rollback();
            }
            update(c, "UPDATE om_conversion SET state = ?, sale_minor = ?, commission_minor = ?, updated_at = ? WHERE network = ? AND order_ref = ? AND click = ?"
                    + " AND (state = 'PENDING' OR state = 'CONFIRMED' AND ? <> 'PENDING')",
                    v.state(), v.saleMinor(), v.commissionMinor(), now, v.network(), v.orderRef(), v.click(), v.state());
            settleCashback(c, v, now);
            try (PreparedStatement p = c.prepareStatement("SELECT state FROM om_conversion WHERE network = ? AND order_ref = ? AND click = ?")) {
                p.setString(1, v.network());
                p.setString(2, v.orderRef());
                p.setString(3, v.click());
                try (ResultSet r = p.executeQuery()) {
                    return r.next() ? Optional.of(r.getString(1)) : Optional.empty();
                }
            }
        });
    }

    /** Writes the entry that brings an order's cashback to what its recorded state gives; none when it is there already. */
    private static void settleCashback(Connection c, Conversion v, long now) throws SQLException {
        String customer;
        long due;
        try (PreparedStatement p = c.prepareStatement("SELECT v.state, v.commission_minor, r.cashback_pct, r.customer FROM om_conversion v"
                + " JOIN om_referral r ON r.click = v.click WHERE v.network = ? AND v.order_ref = ? AND v.click = ? FOR UPDATE")) {
            p.setString(1, v.network());
            p.setString(2, v.orderRef());
            p.setString(3, v.click());
            try (ResultSet r = p.executeQuery()) {
                if (!r.next()) return;
                due = "CONFIRMED".equals(r.getString(1)) ? r.getLong(2) * r.getInt(3) / 100 : 0;
                customer = r.getString(4);
            }
        }
        long given;
        int entries;
        try (PreparedStatement p = c.prepareStatement("SELECT COUNT(*), COALESCE(SUM(amount_minor), 0) FROM om_cashback WHERE network = ? AND order_ref = ?")) {
            p.setString(1, v.network());
            p.setString(2, v.orderRef());
            try (ResultSet r = p.executeQuery()) {
                r.next();
                entries = r.getInt(1);
                given = r.getLong(2);
            }
        }
        if (due == given) return;
        update(c, "INSERT INTO om_cashback (network, order_ref, seq, customer, click, kind, amount_minor, created_at) VALUES (?,?,?,?,?,?,?,?)",
                v.network(), v.orderRef(), entries + 1, customer, v.click(), given == 0 ? "EARNED" : due == 0 ? "REVERSED" : "ADJUSTED", due - given, now);
    }

    /** The balance and the newest entries and withdrawals; what may be withdrawn is for {@link dev.difme.offermate.agent.Cashbacks} to say. */
    public Cashback cashback(String sub, int limit) {
        return db.tx(c -> {
            List<CashbackEntry> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement("SELECT r.store, r.item, b.kind, b.amount_minor, b.created_at FROM om_cashback b"
                    + " JOIN om_referral r ON r.click = b.click WHERE b.customer = ? ORDER BY b.created_at DESC, b.order_ref, b.seq DESC LIMIT ?")) {
                p.setString(1, sub);
                p.setInt(2, limit);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) out.add(new CashbackEntry(r.getString(1), r.getString(2), r.getString(3), r.getLong(4), r.getLong(5)));
                }
            }
            List<Withdrawal> sent = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement("SELECT id, amount_minor, masked, state, created_at FROM om_withdrawal WHERE customer = ? ORDER BY created_at DESC, id DESC LIMIT 10")) {
                p.setString(1, sub);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) sent.add(new Withdrawal(r.getString(1), r.getLong(2), r.getString(3), r.getString(4), r.getLong(5)));
                }
            }
            return new Cashback(balance(c, sub), out, false, 0, sent, true);
        });
    }

    private static long balance(Connection c, String sub) throws SQLException {
        return count(c, "SELECT COALESCE(SUM(amount_minor), 0) FROM om_cashback WHERE customer = ?", sub)
                - count(c, "SELECT COALESCE(SUM(amount_minor), 0) FROM om_withdrawal WHERE customer = ? AND state <> 'REFUSED'", sub);
    }

    /**
     * Writes a withdrawal down, which takes it off the balance. It is written first and the balance looked at after: a
     * shopper has one open at a time ({@code open_for}), so of two requests at once the second sees the first.
     */
    public void addWithdrawal(String id, String sub, byte[] payee, String masked, long amount, long now, long yearStart, long yearMax) {
        db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("INSERT INTO om_withdrawal (id, customer, open_for, payee, masked, amount_minor, state, created_at, next_at) VALUES (?,?,?,?,?,?,'PAYING',?,?)")) {
                p.setString(1, id);
                p.setString(2, sub);
                p.setString(3, sub);
                p.setString(4, java.util.Base64.getEncoder().encodeToString(payee));
                p.setString(5, masked);
                p.setLong(6, amount);
                p.setLong(7, now);
                p.setLong(8, now);
                p.executeUpdate();
            } catch (SQLException e) {
                if (!Db.duplicate(e)) throw e;
                throw new Problem(409, "Your last withdrawal is still on its way.");
            }
            if (balance(c, sub) < 0) throw new Problem(409, "Your cashback is less than that now.");
            try (PreparedStatement p = c.prepareStatement("SELECT COALESCE(SUM(amount_minor), 0) FROM om_withdrawal WHERE customer = ? AND state <> 'REFUSED' AND created_at >= ?")) {
                p.setString(1, sub);
                p.setLong(2, yearStart);
                try (ResultSet r = p.executeQuery()) {
                    r.next();
                    if (r.getLong(1) > yearMax) throw new Problem(409, "That is more than can be paid out to you by 31 March.");
                }
            }
            return null;
        });
    }

    public record Waiting(String customer, byte[] payee, String masked, long amountMinor) {}

    /** The withdrawal to send now, kept from other replicas until {@code again} has passed; none when it is answered. */
    public Optional<Waiting> claimWithdrawal(String id, long now, long again) {
        return db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("UPDATE om_withdrawal SET next_at = ? WHERE id = ? AND state = 'PAYING' AND next_at <= ?")) {
                p.setLong(1, now + again);
                p.setString(2, id);
                p.setLong(3, now);
                if (p.executeUpdate() == 0) return Optional.empty();
            }
            try (PreparedStatement p = c.prepareStatement("SELECT customer, payee, masked, amount_minor FROM om_withdrawal WHERE id = ?")) {
                p.setString(1, id);
                try (ResultSet r = p.executeQuery()) {
                    r.next();
                    return Optional.of(new Waiting(r.getString(1), java.util.Base64.getDecoder().decode(r.getString(2)), r.getString(3), r.getLong(4)));
                }
            }
        });
    }

    /** False when another replica recorded the answer first. */
    public boolean settleWithdrawal(String id, boolean paid) {
        return db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("UPDATE om_withdrawal SET state = ?, open_for = NULL WHERE id = ? AND state = 'PAYING'")) {
                p.setString(1, paid ? "PAID" : "REFUSED");
                p.setString(2, id);
                return p.executeUpdate() == 1;
            }
        });
    }

    public List<String> dueWithdrawals(long now, int limit) {
        return db.tx(c -> {
            List<String> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement("SELECT id FROM om_withdrawal WHERE state = 'PAYING' AND next_at <= ? ORDER BY next_at LIMIT ?")) {
                p.setLong(1, now);
                p.setInt(2, limit);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) out.add(r.getString(1));
                }
            }
            return out;
        });
    }

    /** For the operator: what shoppers can still withdraw, all balances together, what is on its way and what was paid. */
    public record CashbackTotals(long owedMinor, long payingMinor, long paidMinor) {}

    public CashbackTotals cashbackTotals() {
        return db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT (SELECT COALESCE(SUM(amount_minor), 0) FROM om_cashback),"
                    + " COALESCE(SUM(CASE WHEN state = 'PAYING' THEN amount_minor ELSE 0 END), 0), COALESCE(SUM(CASE WHEN state = 'PAID' THEN amount_minor ELSE 0 END), 0) FROM om_withdrawal");
                 ResultSet r = p.executeQuery()) {
                r.next();
                return new CashbackTotals(r.getLong(1) - r.getLong(2) - r.getLong(3), r.getLong(2), r.getLong(3));
            }
        });
    }

    /** A shopper's visit to a store; {@code state}: OPENED until the store reports an order, then the newest report's. */
    public record Referral(String store, String item, String state, long atMs) {}

    public List<Referral> referrals(String sub, int limit) {
        return db.tx(c -> {
            List<Referral> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement("SELECT r.store, r.item, r.created_at,"
                    + " (SELECT v.state FROM om_conversion v WHERE v.click = r.click ORDER BY v.updated_at DESC, v.order_ref LIMIT 1)"
                    + " FROM om_referral r WHERE r.customer = ? AND r.order_id IS NULL ORDER BY r.created_at DESC, r.click LIMIT ?")) {
                p.setString(1, sub);
                p.setInt(2, limit);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) out.add(new Referral(r.getString(1), r.getString(2), r.getString(4) == null ? "OPENED" : r.getString(4), r.getLong(3)));
                }
            }
            return out;
        });
    }

    /** Per store and state, for the operator: orders, their value, the commission and the shoppers' share. OPENED counts visits. */
    public record ReferralTotal(String store, String network, String state, long count, long saleMinor, long commissionMinor, long cashbackMinor) {}

    public List<ReferralTotal> referralTotals() {
        return db.tx(c -> {
            List<ReferralTotal> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement("SELECT store, network, 'OPENED', COUNT(*), 0, 0, 0 FROM om_referral GROUP BY store, network"
                    + " UNION ALL SELECT r.store, r.network, v.state, COUNT(*), SUM(v.sale_minor), SUM(v.commission_minor),"
                    + " SUM(COALESCE((SELECT SUM(b.amount_minor) FROM om_cashback b WHERE b.network = v.network AND b.order_ref = v.order_ref), 0)) FROM om_conversion v"
                    + " JOIN om_referral r ON r.click = v.click GROUP BY r.store, r.network, v.state ORDER BY 1, 2, 3"); ResultSet r = p.executeQuery()) {
                while (r.next()) out.add(new ReferralTotal(r.getString(1), r.getString(2), r.getString(3), r.getLong(4), r.getLong(5), r.getLong(6), r.getLong(7)));
            }
            return out;
        });
    }

    // ---- catalogue -----------------------------------------------------------------------------------------------

    public Optional<String> catalogue() {
        return db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT doc FROM om_catalogue WHERE id = 1")) {
                try (ResultSet r = p.executeQuery()) {
                    return r.next() ? Optional.of(r.getString(1)) : Optional.empty();
                }
            }
        });
    }

    /** Stores the catalogue; {@code onlyIfAbsent} seeds it without replacing an operator's. */
    public void putCatalogue(String doc, boolean onlyIfAbsent, long now) {
        db.tx(c -> {
            if (count(c, "SELECT COUNT(*) FROM om_catalogue WHERE id = 1") == 0) {
                try (PreparedStatement p = c.prepareStatement("INSERT INTO om_catalogue (id, doc, updated_at) VALUES (1,?,?)")) {
                    p.setString(1, doc);
                    p.setLong(2, now);
                    p.executeUpdate();
                } catch (SQLException e) {
                    if (!Db.duplicate(e)) throw e;
                    c.rollback();                               // seeded meanwhile by another instance
                }
                return null;
            }
            if (!onlyIfAbsent) {
                try (PreparedStatement p = c.prepareStatement("UPDATE om_catalogue SET doc = ?, updated_at = ? WHERE id = 1")) {
                    p.setString(1, doc);
                    p.setLong(2, now);
                    p.executeUpdate();
                }
            }
            return null;
        });
    }

    // ---- helpers -------------------------------------------------------------------------------------------------

    private List<String> ids(String sql, String sub, int limit) {
        return db.tx(c -> {
            List<String> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement(sql + " LIMIT ?")) {
                p.setString(1, sub);
                p.setInt(2, limit);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) out.add(r.getString(1));
                }
            }
            return out;
        });
    }

    // ---- buying partners -------------------------------------------------------------------------------------------

    /** kycDigest null: not verified yet. nodeRef null: no mandate registered at the exchange yet. */
    public record PartnerRow(String kycDigest, String kycClaims, long kycAt, Integer nodeRef, long creatingAt) {}

    public Optional<PartnerRow> partner(String sub) {
        return db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT kyc_digest, kyc_claims, kyc_at, node_ref, creating_at FROM om_partner WHERE customer = ?")) {
                p.setString(1, sub);
                try (ResultSet r = p.executeQuery()) {
                    if (!r.next()) return Optional.empty();
                    int node = r.getInt(4);
                    return Optional.of(new PartnerRow(r.getString(1), r.getString(2), r.getLong(3), r.wasNull() ? null : node, r.getLong(5)));
                }
            }
        });
    }

    /** Records the verified person; false when that person is already the partner of another customer. */
    public boolean verifyPartner(String sub, String kycDigest, String claims, long now) {
        return db.tx(c -> {
            try {
                if (update(c, "UPDATE om_partner SET kyc_digest = ?, kyc_claims = ?, kyc_at = ? WHERE customer = ?", kycDigest, claims, now, sub) == 1) return true;
                return update(c, "INSERT INTO om_partner (customer, kyc_digest, kyc_claims, kyc_at, creating_at) VALUES (?,?,?,?,0)", sub, kycDigest, claims, now) == 1;
            } catch (SQLException e) {
                if (!Db.duplicate(e)) throw e;
                c.rollback();
                return false;
            }
        });
    }

    public void setNodeRef(String sub, int nodeRef) {
        db.tx(c -> update(c, "UPDATE om_partner SET node_ref = ? WHERE customer = ?", nodeRef, sub));
    }

    /** Takes the partner's set-up lock (one mandate set up at a time); a lock older than {@code staleBefore} is taken over. */
    public boolean lockPartner(String sub, long now, long staleBefore) {
        return db.tx(c -> update(c, "UPDATE om_partner SET creating_at = ? WHERE customer = ? AND (creating_at = 0 OR creating_at < ?)", now, sub, staleBefore) == 1);
    }

    public void unlockPartner(String sub) {
        db.tx(c -> update(c, "UPDATE om_partner SET creating_at = 0 WHERE customer = ?", sub));
    }

    public void addKycRequest(String sub, String id, long expiresAt) {
        db.tx(c -> update(c, "INSERT INTO om_kyc_request (id, customer, expires_at) VALUES (?,?,?)", id, sub, expiresAt));
    }

    /** The request's expiry, if it is this customer's. */
    public Optional<Long> kycRequest(String sub, String id) {
        return db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT expires_at FROM om_kyc_request WHERE customer = ? AND id = ?")) {
                p.setString(1, sub);
                p.setString(2, id);
                try (ResultSet r = p.executeQuery()) {
                    return r.next() ? Optional.of(r.getLong(1)) : Optional.empty();
                }
            }
        });
    }

    /** Open requests; expired ones are forgotten on the way. */
    public long openKycRequests(String sub, long now) {
        return db.tx(c -> {
            update(c, "DELETE FROM om_kyc_request WHERE customer = ? AND expires_at < ?", sub, now);
            return count(c, "SELECT COUNT(*) FROM om_kyc_request WHERE customer = ?", sub);
        });
    }

    public void removeKycRequest(String sub, String id) {
        db.tx(c -> update(c, "DELETE FROM om_kyc_request WHERE customer = ? AND id = ?", sub, id));
    }

    /** Whose exchange node this is; empty for a partner that isn't a person here (it can't be asked to buy). */
    public Optional<String> partnerByNode(int nodeRef) {
        return db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT customer FROM om_partner WHERE node_ref = ?")) {
                p.setInt(1, nodeRef);
                try (ResultSet r = p.executeQuery()) {
                    return r.next() ? Optional.of(r.getString(1)) : Optional.empty();
                }
            }
        });
    }

    public record PurchaseRow(String id, String orderId, int nodeRef, String customer, long amountMinor, String state, String code, String reference,
                              long expiresAt) {}

    private static final String PURCHASE = "SELECT id, order_id, node_ref, customer, amount, state, code, reference, expires_at FROM om_purchase ";

    private List<PurchaseRow> purchases(String where, Object... args) {
        return db.tx(c -> {
            List<PurchaseRow> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement(PURCHASE + where)) {
                for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) out.add(new PurchaseRow(r.getString(1), r.getString(2), r.getInt(3), r.getString(4), r.getLong(5), r.getString(6),
                            r.getString(7), r.getString(8), r.getLong(9)));
                }
            }
            return out;
        });
    }

    public void askPurchase(PurchaseRow t, long now) {
        db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("""
                    INSERT INTO om_purchase (id, order_id, node_ref, customer, amount, state, expires_at, created_at) VALUES (?,?,?,?,?,'WAITING',?,?)""")) {
                p.setString(1, t.id());
                p.setString(2, t.orderId());
                p.setInt(3, t.nodeRef());
                p.setString(4, t.customer());
                p.setLong(5, t.amountMinor());
                p.setLong(6, t.expiresAt());
                p.setLong(7, now);
                return p.executeUpdate();
            }
        });
    }

    /** The order's purchase the exchange has not heard the outcome of yet. */
    public Optional<PurchaseRow> purchaseOf(String orderId) {
        return purchases("WHERE order_id = ? AND state <> 'SETTLED'", orderId).stream().findFirst();
    }

    /** What a partner can still buy, oldest first. */
    public List<PurchaseRow> openPurchases(String sub, long now) {
        return purchases("WHERE customer = ? AND state IN ('WAITING', 'STARTED') AND expires_at >= ? ORDER BY created_at", sub, now);
    }

    public Optional<PurchaseRow> purchase(String sub, String id) {
        return purchases("WHERE customer = ? AND id = ?", sub, id).stream().findFirst();
    }

    /** The partner starts, in time and once: until {@code expiresAt}. */
    public boolean startPurchase(String id, long now, long expiresAt) {
        return db.tx(c -> update(c, "UPDATE om_purchase SET state = 'STARTED', expires_at = ? WHERE id = ? AND state = 'WAITING' AND expires_at >= ?",
                expiresAt, id, now)) == 1;
    }

    /** The partner's answer, in time and once. */
    public boolean answerPurchase(String id, String code, String reference, long now) {
        return db.tx(c -> update(c, "UPDATE om_purchase SET state = 'ANSWERED', code = ?, reference = ? WHERE id = ? AND state IN ('WAITING', 'STARTED') AND expires_at >= ?",
                code, reference, id, now)) == 1;
    }

    /** No answer in time is an answer; false when one came at the last moment. */
    public boolean lapsePurchase(String id, String code, long now) {
        return db.tx(c -> update(c, "UPDATE om_purchase SET state = 'ANSWERED', code = ? WHERE id = ? AND state IN ('WAITING', 'STARTED') AND expires_at < ?",
                code, id, now)) == 1;
    }

    public void settlePurchase(String id) {
        db.tx(c -> update(c, "UPDATE om_purchase SET state = 'SETTLED' WHERE id = ?", id));
    }

    public record PartnerMandateRow(long id, String doc, String state, int awards, long yieldMinor, long createdAt) {}

    public void insertPartnerMandate(String sub, long id, String doc, String state, long now) {
        db.tx(c -> update(c, "INSERT INTO om_partner_mandate (id, customer, doc, state, awards, yield_minor, created_at) VALUES (?,?,?,?,0,0,?)",
                id, sub, doc, state, now));
    }

    public List<PartnerMandateRow> partnerMandates(String sub) {
        return db.tx(c -> {
            List<PartnerMandateRow> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement(
                    "SELECT id, doc, state, awards, yield_minor, created_at FROM om_partner_mandate WHERE customer = ? ORDER BY created_at DESC, id DESC")) {
                p.setString(1, sub);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) out.add(new PartnerMandateRow(r.getLong(1), r.getString(2), r.getString(3), r.getInt(4), r.getLong(5), r.getLong(6)));
                }
            }
            return out;
        });
    }

    /** Saves what changed; false when the row was no longer in {@code fromState} (another request moved it first). */
    public boolean savePartnerMandate(String sub, long id, String fromState, String doc, String state, int awards, long yieldMinor) {
        return db.tx(c -> update(c, "UPDATE om_partner_mandate SET doc = ?, state = ?, awards = ?, yield_minor = ? WHERE customer = ? AND id = ? AND state = ?",
                doc, state, awards, yieldMinor, sub, id, fromState) == 1);
    }

    public record PartnerEvent(String text, Long yieldMinor, long at) {}

    public void partnerEvent(String sub, Long mandateId, String id, String text, Long yieldMinor, long at) {
        db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("INSERT INTO om_partner_event (id, customer, text, yield_minor, at, mandate_id) VALUES (?,?,?,?,?,?)")) {
                p.setString(1, id);
                p.setString(2, sub);
                p.setString(3, text.length() > 200 ? text.substring(0, 200) : text);
                if (yieldMinor == null) p.setNull(4, java.sql.Types.BIGINT);
                else p.setLong(4, yieldMinor);
                p.setLong(5, at);
                if (mandateId == null) p.setNull(6, java.sql.Types.BIGINT);
                else p.setLong(6, mandateId);
                return p.executeUpdate();
            }
        });
    }

    public List<PartnerEvent> partnerEvents(String sub, int limit) {
        return events("customer", sub, limit);
    }

    /** What happened to one card budget, the newest first. */
    public List<PartnerEvent> mandateEvents(long mandateId, int limit) {
        return events("mandate_id", mandateId, limit);
    }

    private List<PartnerEvent> events(String column, Object value, int limit) {
        return db.tx(c -> {
            List<PartnerEvent> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement("SELECT text, yield_minor, at FROM om_partner_event WHERE " + column + " = ? ORDER BY at DESC, id DESC")) {
                p.setObject(1, value);
                p.setMaxRows(limit);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) {
                        long y = r.getLong(2);
                        Long yieldMinor = r.wasNull() ? null : y;
                        out.add(new PartnerEvent(r.getString(1), yieldMinor, r.getLong(3)));
                    }
                }
            }
            return out;
        });
    }

    private static int update(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
            return p.executeUpdate();
        }
    }

    private static long count(Connection c, String sql, String... args) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) p.setString(i + 1, args[i]);
            try (ResultSet r = p.executeQuery()) {
                r.next();
                return r.getLong(1);
            }
        }
    }

    // ---- household bills -------------------------------------------------------------------------------------------

    public record KeptBill(String id, Bills.Kept doc) {}

    public record DueBill(String customer, String id) {}

    public enum Added { ADDED, SAME, FULL }

    /** {@code same}: a digest that is equal for the same account of the same shopper. */
    public Added addBill(String sub, String id, String same, Bills.Kept doc, int max, long nextAt) {
        return db.tx(c -> {
            if (count(c, "SELECT COUNT(*) FROM om_bill WHERE customer = ?", sub) >= max) return Added.FULL;
            try (PreparedStatement p = c.prepareStatement("INSERT INTO om_bill (id, customer, same, doc, lease_until, next_at) VALUES (?,?,?,?,0,?)")) {
                p.setString(1, id);
                p.setString(2, sub);
                p.setString(3, same);
                p.setString(4, write(doc));
                p.setLong(5, nextAt);
                p.executeUpdate();
                return Added.ADDED;
            } catch (SQLException e) {
                if (!Db.duplicate(e)) throw e;
                c.rollback();
                return Added.SAME;
            }
        });
    }

    public List<KeptBill> bills(String sub) {
        return db.tx(c -> {
            List<KeptBill> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement("SELECT id, doc FROM om_bill WHERE customer = ? ORDER BY id")) {
                p.setString(1, sub);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) out.add(new KeptBill(r.getString(1), read(r.getString(2))));
                }
            }
            return out;
        });
    }

    public Optional<Bills.Kept> bill(String sub, String id) {
        return bills(sub).stream().filter(b -> b.id().equals(id)).map(KeptBill::doc).findFirst();
    }

    /** The bill whose limit the bank was asked for under this state. */
    public Optional<String> billAsked(String sub, String state) {
        return db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT id FROM om_bill WHERE customer = ? AND asked = ?")) {
                p.setString(1, sub);
                p.setString(2, state);
                try (ResultSet r = p.executeQuery()) {
                    return r.next() ? Optional.of(r.getString(1)) : Optional.empty();
                }
            }
        });
    }

    public void askedBill(String id, String state) {
        db.tx(c -> update(c, "UPDATE om_bill SET asked = ? WHERE id = ?", state, id));
    }

    public void keepBill(String id, Bills.Kept doc) {
        db.tx(c -> update(c, "UPDATE om_bill SET doc = ? WHERE id = ?", write(doc), id));
    }

    public void removeBill(String sub, String id) {
        db.tx(c -> update(c, "DELETE FROM om_bill WHERE customer = ? AND id = ?", sub, id));
    }

    public List<DueBill> dueBills(long now, int limit) {
        return db.tx(c -> {
            List<DueBill> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement("SELECT customer, id FROM om_bill WHERE next_at < ? AND lease_until < ? ORDER BY next_at LIMIT ?")) {
                p.setLong(1, now);
                p.setLong(2, now);
                p.setInt(3, limit);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) out.add(new DueBill(r.getString(1), r.getString(2)));
                }
            }
            return out;
        });
    }

    public boolean leaseBill(String id, long now) {
        return db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("UPDATE om_bill SET lease_until = ? WHERE id = ? AND lease_until < ?")) {
                p.setLong(1, now + LEASE_MS);
                p.setString(2, id);
                p.setLong(3, now);
                return p.executeUpdate() == 1;
            }
        });
    }

    public void unleaseBill(String id, long next) {
        db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("UPDATE om_bill SET lease_until = 0, next_at = ? WHERE id = ?")) {
                p.setLong(1, next);
                p.setString(2, id);
                return p.executeUpdate();
            }
        });
    }

    private static String write(Bills.Kept doc) {
        try {
            return Jose.JSON.writeValueAsString(doc);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Bills.Kept read(String doc) {
        try {
            return Jose.JSON.readValue(doc, Bills.Kept.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("a stored bill is unreadable", e);
        }
    }
}
