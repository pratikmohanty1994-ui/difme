package dev.difme.core.cmd.device;

import dev.difme.grpc.payments.v1.RehydrateRequest;
import dev.difme.grpc.payments.v1.SubmitPaymentRequest;
import io.agroal.api.AgroalDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Which phone may pay from which account (core.payment_device). The hub answers anyone on the internet, so a payment
 * from it needs the signature of a device registered for the debited account. The attestation verdict is something
 * else: it says how far to trust a phone's own fraud score, and its absence stops nothing.
 */
@ApplicationScoped
public class PaymentDevices {
    @Inject AgroalDataSource db;
    @Inject MeterRegistry metrics;
    @ConfigProperty(name = "difme.offline.release-after") Duration releaseAfter;

    /**
     * Why the payment is refused, or null when its account's own phone signed it. A phone that was removed is still
     * believed for a while about what it signed before that: its owner may have paid with it while it was offline.
     * Somebody who holds the phone can set its clock back, and gets no further than what is in its reserve.
     */
    public String refusal(SubmitPaymentRequest r, UUID debitAccount) {
        String why = null;
        // the phone signs no bank, so one that comes along was put there by somebody else
        if (!r.getTargetBank().isEmpty()) why = "a phone's payment names no bank";
        else {
            Key key = r.getIntentSignature().isEmpty() ? null : key(debitAccount, r.getDeviceId());
            if (key != null && key.revokedAt() != null && (r.getClientTimestampMs() > key.revokedAt().toEpochMilli()
                    || Instant.now().isAfter(key.revokedAt().plus(releaseAfter)))) key = null;
            if (key == null || !SignedIntent.verify(key.sec1(), r)) why = "not signed by a device registered for the account";
        }
        if (why != null) metrics.counter("difme_device_payments_refused_total").increment();
        return why;
    }

    /** When the phone that signed this request was registered for the account, or null when none did. */
    public Instant registered(RehydrateRequest r, UUID account) {
        Key key = r.getSignature().isEmpty() ? null : key(account, r.getDeviceId());
        if (key != null && key.revokedAt() == null && SignedIntent.verify(key.sec1(), r)) return key.registeredAt();
        metrics.counter("difme_device_catch_ups_refused_total").increment();
        return null;
    }

    private record Key(byte[] sec1, Instant registeredAt, Instant revokedAt) {}

    public record Device(String device_id, String registered_at) {}

    public record Removed(String device_id, String registered_at, String removed_at) {}

    /** Registers the phone, or its new key when it was registered before. */
    public void register(UUID account, String device, byte[] publicKey) {
        write("INSERT INTO core.payment_device (account_id, device_id, public_key) VALUES (?, ?, ?) ON CONFLICT (account_id, device_id) "
                + "DO UPDATE SET public_key = excluded.public_key, registered_at = now(), revoked_at = NULL", account, device, publicKey);
    }

    /** @return false when the account has no such phone */
    public boolean revoke(UUID account, String device) {
        return write("UPDATE core.payment_device SET revoked_at = now() WHERE account_id = ? AND device_id = ? AND revoked_at IS NULL", account, device) == 1;
    }

    public List<Device> of(UUID account) {
        return list("SELECT device_id, registered_at FROM core.payment_device WHERE account_id = ? AND revoked_at IS NULL ORDER BY registered_at",
                r -> new Device(r.getString(1), r.getTimestamp(2).toInstant().toString()), account);
    }

    /** The phones removed in the last 90 days: one that was linked, paid and was removed again must not go unseen. */
    public List<Removed> removed(UUID account) {
        return list("SELECT device_id, registered_at, revoked_at FROM core.payment_device WHERE account_id = ? AND revoked_at > now() - interval '90 days' ORDER BY revoked_at",
                r -> new Removed(r.getString(1), r.getTimestamp(2).toInstant().toString(), r.getTimestamp(3).toInstant().toString()), account);
    }

    private interface Row<T> { T read(ResultSet r) throws SQLException; }

    private <T> List<T> list(String sql, Row<T> row, Object... args) {
        try (Connection c = db.getConnection(); PreparedStatement q = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) q.setObject(i + 1, args[i]);
            List<T> out = new ArrayList<>();
            try (ResultSet r = q.executeQuery()) {
                while (r.next()) out.add(row.read(r));
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The account's standing in the account master ("ACTIVE", "FROZEN", ...), or null when core has no such account. */
    public String standing(UUID account) {
        try (Connection c = db.getConnection();
             PreparedStatement q = c.prepareStatement("SELECT status FROM bulk_ref.account_status WHERE account_id = ?")) {
            q.setString(1, account.toString());
            try (ResultSet r = q.executeQuery()) {
                return r.next() ? r.getString(1) : null;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private int write(String sql, Object... args) {
        try (Connection c = db.getConnection(); PreparedStatement q = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) q.setObject(i + 1, args[i]);
            return q.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private Key key(UUID account, String device) {
        if (device.isEmpty() || device.length() > 128 || device.indexOf(0) >= 0) return null;
        try (Connection c = db.getConnection();
             PreparedStatement q = c.prepareStatement("SELECT public_key, registered_at, revoked_at FROM core.payment_device WHERE account_id = ? AND device_id = ?")) {
            q.setObject(1, account);
            q.setString(2, device);
            try (ResultSet r = q.executeQuery()) {
                return r.next() ? new Key(r.getBytes(1), r.getTimestamp(2).toInstant(), r.getTimestamp(3) == null ? null : r.getTimestamp(3).toInstant()) : null;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);   // unknown is not a yes: the hub reports an outage and the phone keeps the payment
        }
    }
}
