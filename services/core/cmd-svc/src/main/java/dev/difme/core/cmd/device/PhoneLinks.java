package dev.difme.core.cmd.device;

import dev.difme.core.common.resilience.TxRetry;
import dev.difme.core.common.Uuid7;
import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * How a phone gets to pay from an account (ADR-016). The first one is linked on the strength of the bank sign-in. Each
 * further one waits for a phone that is linked already: it is told by push, its owner compares a code that both phones
 * show, and the answer counts only with that phone's own signature.
 *
 * <p>Taking all phones away must not be the way around that. After a removal a new phone is "the first" only when a
 * waiting time has passed; until then the removed phones are told as well, and may say no.
 */
@ApplicationScoped
public class PhoneLinks {
    static final int A_DAY = 5;

    @Inject AgroalDataSource db;
    @ConfigProperty(name = "difme.phones.ask-for") Duration askFor;
    @ConfigProperty(name = "difme.phones.after-removal") Duration afterRemoval;

    /** @param linked the phone may pay now. Otherwise {@code request} waits, and {@code freeAt} is when it needs no phone's word (null: it always does) */
    public record Asked(boolean linked, UUID request, String code, Instant freeAt) {}

    public record Waiting(String request_id, String device_id, String public_key, String code, String asked_at, String expires_at) {}

    public enum Answer { DONE, GONE, NOT_YOURS }

    /** Too many requests in a day. */
    public static final class Refused extends RuntimeException {
        Refused(String why) { super(why); }
    }

    private record Phone(String id, byte[] key, Instant revoked) {}

    private record Link(UUID id, String device, byte[] key, String topic, Instant asked, String held) {}

    /**
     * Links the phone or asks for it. The same phone asks the same again until it is linked, so this is also how it
     * hears of the answer.
     *
     * @param topic the push topic the phone listens to, null when it has none
     * @param held where the phone proved that its key is ({@link KeyProof}), null when it did not
     */
    public Asked ask(UUID account, String device, byte[] key, String topic, String held) {
        return tx(c -> {
            Instant now = now(c);
            List<Phone> phones = phones(c, account);
            Phone same = phones.stream().filter(p -> p.revoked() == null && p.id().equals(device) && Arrays.equals(p.key(), key)).findFirst().orElse(null);
            if (same != null) {
                update(c, "UPDATE core.payment_device SET push_topic = ?, key_held = coalesce(?, key_held) WHERE account_id = ? AND device_id = ?", topic, held, account, device);
                return new Asked(true, null, null, null);
            }
            Link link = waiting(c, account, now).stream().filter(l -> l.device().equals(device) && Arrays.equals(l.key(), key)).findFirst().orElse(null);
            boolean active = phones.stream().anyMatch(p -> p.revoked() == null);
            Instant last = phones.stream().map(Phone::revoked).filter(java.util.Objects::nonNull).max(Instant::compareTo).orElse(null);
            Instant free = active ? null : last == null ? now : last.plus(afterRemoval);
            if (free != null && !free.isAfter(now)) {
                link(c, account, device, key, topic, held);
                if (link != null) update(c, "UPDATE core.phone_link SET state = 'LINKED' WHERE id = ?", link.id());
                return new Asked(true, null, null, null);
            }
            if (link == null) {
                if (!query(c, "SELECT 1 FROM core.phone_link WHERE account_id = ? AND asked_at > now() - interval '1 day'", r -> 1, account).stream().skip(A_DAY - 1L).toList().isEmpty())
                    throw new Refused("too many phones asked today; try again tomorrow or call the bank");
                link = new Link(newId(now), device, key, topic, now, held);
                update(c, "INSERT INTO core.phone_link (id, account_id, device_id, public_key, push_topic, key_held) VALUES (?, ?, ?, ?, ?, ?)", link.id(), account, device, key, topic, held);
                notice(c, account, now.minus(afterRemoval), "Another phone wants to pay from your account",
                        "Open the bank app to approve or decline it. If you didn't ask for this, decline and call the bank.");
            }
            return new Asked(false, link.id(), code(link.id(), key), free);
        });
    }

    /** The requests that wait for an answer. */
    public List<Waiting> waiting(UUID account) {
        return tx(c -> waiting(c, account, now(c)).stream().map(l -> new Waiting(l.id().toString(), l.device(), java.util.HexFormat.of().formatHex(l.key()), code(l.id(), l.key()),
                l.asked().toString(), l.asked().plus(askFor).toString())).toList());
    }

    /** The answer of phone {@code by}, which signed it: a linked phone says yes or no, one removed lately only no. */
    public Answer answer(UUID account, UUID request, String by, boolean approve, byte[] signature) {
        return tx(c -> {
            Instant now = now(c);
            Phone p = phones(c, account).stream().filter(x -> x.id().equals(by)).findFirst().orElse(null);
            if (p == null || p.revoked() != null && (approve || !p.revoked().plus(afterRemoval).isAfter(now))) return Answer.NOT_YOURS;
            Link l = waiting(c, account, now).stream().filter(x -> x.id().equals(request)).findFirst().orElse(null);
            if (l == null) return Answer.GONE;
            if (!SignedIntent.verify(p.key(), account, by, request, l.device(), l.key(), approve, signature)) return Answer.NOT_YOURS;
            update(c, "UPDATE core.phone_link SET state = ?, decided_by = ? WHERE id = ?", approve ? "LINKED" : "DECLINED", by, request);
            if (approve) link(c, account, l.device(), l.key(), l.topic(), l.held());
            return Answer.DONE;
        });
    }

    /** Takes the phone away, and tells it and the others. @return false when the account has no such phone */
    public boolean remove(UUID account, String device) {
        return tx(c -> {
            if (query(c, "SELECT 1 FROM core.payment_device WHERE account_id = ? AND device_id = ? AND revoked_at IS NULL", r -> 1, account, device).isEmpty()) return false;
            notice(c, account, null, "A phone was removed from your account", "It can no longer pay. If that wasn't you, call the bank now.");
            return update(c, "UPDATE core.payment_device SET revoked_at = now() WHERE account_id = ? AND device_id = ? AND revoked_at IS NULL", account, device) == 1;
        });
    }

    private static void link(Connection c, UUID account, String device, byte[] key, String topic, String held) throws SQLException {
        // the others hear of it; this phone knows
        notice(c, account, null, "A phone was linked to your account", "It can pay from your account now. If that wasn't you, remove it in the bank app and call the bank.");
        update(c, "INSERT INTO core.payment_device (account_id, device_id, public_key, push_topic, key_held) VALUES (?, ?, ?, ?, ?) ON CONFLICT (account_id, device_id) "
                + "DO UPDATE SET public_key = excluded.public_key, push_topic = excluded.push_topic, key_held = excluded.key_held, registered_at = now(), revoked_at = NULL", account, device, key, topic, held);
    }

    /** Tells the account's phones; those removed after {@code since} as well, unless it is null. */
    static void notice(Connection c, UUID account, Instant since, String title, String body) throws SQLException {
        for (String topic : query(c, "SELECT push_topic FROM core.payment_device WHERE account_id = ? AND push_topic IS NOT NULL AND (revoked_at IS NULL OR revoked_at > ?)",
                r -> r.getString(1), account, java.sql.Timestamp.from(since == null ? Instant.now().plus(Duration.ofDays(1)) : since)))
            update(c, "INSERT INTO core.push_notice (id, topic, title, body) VALUES (?, ?, ?, ?)", newId(Instant.now()), topic, title, body);
    }

    /** Six digits both phones show, so that a yes is to this phone and not to one that asked at the same time. */
    static String code(UUID request, byte[] key) {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            d.update(request.toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            byte[] h = d.digest(key);
            return String.format(Locale.ROOT, "%06d", (java.nio.ByteBuffer.wrap(h).getInt() & 0x7fff_ffff) % 1_000_000);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);   // every JDK has it
        }
    }

    private List<Link> waiting(Connection c, UUID account, Instant now) throws SQLException {
        return query(c, "SELECT id, device_id, public_key, push_topic, asked_at, key_held FROM core.phone_link WHERE account_id = ? AND state = 'WAITING' ORDER BY asked_at",
                r -> new Link(r.getObject(1, UUID.class), r.getString(2), r.getBytes(3), r.getString(4), r.getTimestamp(5).toInstant(), r.getString(6)), account)
                .stream().filter(l -> l.asked().plus(askFor).isAfter(now)).toList();
    }

    private static List<Phone> phones(Connection c, UUID account) throws SQLException {
        return query(c, "SELECT device_id, public_key, revoked_at FROM core.payment_device WHERE account_id = ?",
                r -> new Phone(r.getString(1), r.getBytes(2), r.getTimestamp(3) == null ? null : r.getTimestamp(3).toInstant()), account);
    }

    /** The database's clock, which also wrote the times it is compared with. */
    private static Instant now(Connection c) throws SQLException {
        return query(c, "SELECT now()", r -> r.getTimestamp(1).toInstant()).getFirst();
    }

    private static UUID newId(Instant now) { return Uuid7.of(now, ThreadLocalRandom.current()); }

    interface Work<T> { T with(Connection c) throws SQLException; }

    interface Row<T> { T read(ResultSet r) throws SQLException; }

    /** Serializable: of two phones that ask to be the first at once, one waits for the other's word. */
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
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    static <T> List<T> query(Connection c, String sql, Row<T> row, Object... args) throws SQLException {
        try (PreparedStatement q = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) q.setObject(i + 1, args[i]);
            List<T> out = new ArrayList<>();
            try (ResultSet r = q.executeQuery()) {
                while (r.next()) out.add(row.read(r));
            }
            return out;
        }
    }

    static int update(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement q = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) q.setObject(i + 1, args[i]);
            return q.executeUpdate();
        }
    }
}
