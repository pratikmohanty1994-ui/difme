package dev.difme.core.rehydration;

import dev.difme.grpc.payments.v1.PaymentOutcome;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * What became of an account's payments since a phone last asked: from the read model, which has an index for it. A
 * position is a time (microseconds) at which the read model took a payment's event in. Those times are given out before a
 * transaction commits, so at the end a phone is sent back a little and hears some outcomes twice, which changes nothing.
 */
final class Outcomes {
    /** Longer than any transaction of projection-svc. */
    static final String OVERLAP = "interval '2 minutes'";

    /** @param next the position for the next request */
    record Page(List<PaymentOutcome> outcomes, long next, boolean complete) {}

    private Outcomes() {}

    static Page read(Connection c, UUID account, long from, int max) throws SQLException {
        // the clock first: what commits after this has a later time than it, or falls in the overlap
        long end;
        try (PreparedStatement q = c.prepareStatement("SELECT (extract(epoch FROM now() - " + OVERLAP + ") * 1000000)::bigint"); ResultSet r = q.executeQuery()) {
            r.next();
            end = r.getLong(1);
        }
        try (PreparedStatement q = c.prepareStatement("SELECT idempotency_key::text, status, (extract(epoch FROM projected_at) * 1000000)::bigint FROM read.payment_view "
                + "WHERE debit_account_id = ? AND projected_at >= timestamptz 'epoch' + ? * interval '1 microsecond' AND idempotency_key IS NOT NULL "
                + "ORDER BY projected_at LIMIT ?")) {
            q.setObject(1, account);
            q.setLong(2, from);
            q.setInt(3, max + 1);
            List<PaymentOutcome> out = new ArrayList<>();
            try (ResultSet r = q.executeQuery()) {
                while (r.next()) {
                    if (out.size() == max) return new Page(out, r.getLong(3), false);
                    out.add(PaymentOutcome.newBuilder().setIdempotencyKey(r.getString(1)).setStatus(r.getString(2)).build());
                }
            }
            return new Page(out, Math.max(from, end), true);
        }
    }
}
