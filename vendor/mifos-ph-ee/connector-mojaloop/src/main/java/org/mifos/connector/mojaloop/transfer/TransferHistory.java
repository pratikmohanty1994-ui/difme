package org.mifos.connector.mojaloop.transfer;

import com.ilp.conditions.models.pdp.Transaction;
import org.mifos.connector.common.mojaloop.dto.TransferSwitchResponseDTO;

import java.time.Instant;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * DIFME (D4): the transfers this connector committed as the payee, so it can answer the switch's GET /transfers/{id}
 * (FSPIOP: the payee repeats its PUT /transfers/{id} callback, or PUT .../error 3208 when it has no such transfer).
 * Kept for a day, in memory: after a connector restart an earlier transfer is answered "not found" and the switch's
 * own record (the hub's transfer state) stays authoritative; the payee's ledger holds the booking either way.
 */
public final class TransferHistory {
    public record Committed(TransferSwitchResponseDTO response, Transaction transaction, String callbackHost, Instant at) {}

    static final int MAX = 100_000;
    static final long KEEP_SECONDS = 24 * 3600;
    private static final Map<String, Committed> COMMITTED = new ConcurrentHashMap<>();

    private TransferHistory() {}

    /** Called when the payee's COMMITTED callback goes to the switch. */
    public static void committed(String transferId, TransferSwitchResponseDTO response, Transaction transaction, String callbackHost) {
        if (transferId == null || response == null || transaction == null) return;
        Instant now = Instant.now();
        if (COMMITTED.size() >= MAX) prune(now);
        COMMITTED.put(transferId, new Committed(response, transaction, callbackHost, now));
    }

    /** The committed transfer, or null when unknown or older than a day. */
    public static Committed find(String transferId) {
        if (transferId == null) return null;
        Committed c = COMMITTED.get(transferId);
        if (c == null) return null;
        if (c.at().plusSeconds(KEEP_SECONDS).isBefore(Instant.now())) {
            COMMITTED.remove(transferId, c);
            return null;
        }
        return c;
    }

    static void prune(Instant now) {
        for (Iterator<Committed> it = COMMITTED.values().iterator(); it.hasNext(); ) {
            if (it.next().at().plusSeconds(KEEP_SECONDS).isBefore(now)) it.remove();
        }
        // still full of recent transfers: drop the oldest tenth rather than grow without bound
        if (COMMITTED.size() >= MAX) {
            COMMITTED.entrySet().stream().sorted(Map.Entry.comparingByValue((a, b) -> a.at().compareTo(b.at())))
                    .limit(MAX / 10).map(Map.Entry::getKey).toList().forEach(COMMITTED::remove);
        }
    }

    static void clear() { COMMITTED.clear(); }
}
