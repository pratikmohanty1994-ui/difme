package dev.difme.core.saga.lending;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/**
 * Fineract's external business events (ADR-025), as its Kafka producer sends them: the record key is the aggregate root
 * (the loan, for loan events; 8 bytes, big-endian) and the value an Avro {@code MessageV1} envelope (id, source, type,
 * category, … data), in Avro's single-object encoding. Only the envelope's type and category are read (Avro binary: a long, then length-prefixed
 * strings, all zig-zag varints), so no Avro library or schema registry is needed. The events that change a loan's
 * class or collection case refresh that loan in the portfolio run's view.
 */
public final class LoanEvents {
    private LoanEvents() {}

    /** Events that change what the collections queue shows for a loan. */
    public static final Set<String> REFRESHING = Set.of("LoanTransactionMakeRepaymentPostBusinessEvent", "LoanDelinquencyRangeChangeBusinessEvent",
            "LoanChargeOffPostBusinessEvent", "LoanUndoChargeOffBusinessEvent", "LoanRescheduledDueAdjustScheduleBusinessEvent",
            "LoanAdjustTransactionBusinessEvent", "LoanApplyOverdueChargeBusinessEvent");

    public record Envelope(long id, String source, String type, String category) {}

    /** The envelope's leading fields; null when the bytes are not a MessageV1. */
    public static Envelope envelope(byte[] value) {
        if (value == null) return null;
        try {
            ByteBuffer b = ByteBuffer.wrap(value);
            // Fineract writes Avro's single-object encoding: C3 01 and the schema's 8-byte fingerprint come first. A bare
            // record can't start with C3: that byte makes the id negative, and Fineract's ids are not.
            if (value.length > 10 && value[0] == (byte) 0xC3 && value[1] == 1) b.position(10);
            long id = varlong(b);
            return new Envelope(id, string(b), string(b), string(b));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The loan id a loan event refers to (its Kafka key), or null when it is not a loan event that refreshes a case. */
    public static String refreshes(byte[] key, byte[] value) {
        Envelope e = envelope(value);
        if (e == null || !"LOAN".equals(e.category()) || !REFRESHING.contains(e.type()) || key == null || key.length != 8) return null;
        long loan = ByteBuffer.wrap(key).getLong();
        return loan > 0 ? Long.toString(loan) : null;
    }

    /** The savings account a deposit went to (its Kafka key), or null for any other event. */
    public static String deposited(byte[] key, byte[] value) {
        Envelope e = envelope(value);
        if (e == null || !"SavingsDepositBusinessEvent".equals(e.type()) || key == null || key.length != 8) return null;
        long account = ByteBuffer.wrap(key).getLong();
        return account > 0 ? Long.toString(account) : null;
    }

    static long varlong(ByteBuffer b) {
        long raw = 0;
        int shift = 0;
        while (true) {
            byte x = b.get();
            raw |= (long) (x & 0x7f) << shift;
            if ((x & 0x80) == 0) break;
            shift += 7;
            if (shift > 63) throw new IllegalArgumentException("varint too long");
        }
        return (raw >>> 1) ^ -(raw & 1);
    }

    static String string(ByteBuffer b) {
        long n = varlong(b);
        if (n < 0 || n > b.remaining() || n > 1_024) throw new IllegalArgumentException("bad string length");
        byte[] s = new byte[(int) n];
        b.get(s);
        return new String(s, StandardCharsets.UTF_8);
    }
}
