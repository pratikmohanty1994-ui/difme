package dev.difme.core.cmd.ledger;

import com.tigerbeetle.AccountBatch;
import com.tigerbeetle.AccountFlags;
import com.tigerbeetle.Client;
import com.tigerbeetle.CreateAccountResult;
import com.tigerbeetle.CreateAccountResultBatch;
import com.tigerbeetle.CreateTransferResult;
import com.tigerbeetle.CreateTransferResultBatch;
import com.tigerbeetle.IdBatch;
import com.tigerbeetle.TransferBatch;
import com.tigerbeetle.TransferFlags;
import com.tigerbeetle.UInt128;
import dev.difme.core.cmd.device.OfflineReserve;
import dev.difme.core.consistency.Consistency;
import dev.difme.core.consistency.ConsistencyProfile;
import io.quarkus.runtime.ShutdownEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.faulttolerance.Timeout;

/**
 * TigerBeetle double-entry ledger (PDF §8, STRICT). Transfer ids are derived from payment id + step, so a Temporal
 * retry re-submits the same id and TigerBeetle answers "exists" — idempotent by construction (TLA+ Ledger.tla).
 */
@ApplicationScoped
public class LedgerClient implements OfflineReserve.Ledger {
    public static final int CODE_PAYMENT = 1;
    /** A customer's own money, set aside for one of their phones. */
    private static final int ACCOUNT_CODE_OFFLINE = 11;

    private final Client client;
    private final int ledger;

    public LedgerClient(@ConfigProperty(name = "difme.tigerbeetle.cluster-id") long clusterId,
                        @ConfigProperty(name = "difme.tigerbeetle.addresses") String addresses,
                        @ConfigProperty(name = "difme.tigerbeetle.ledger") int ledger) {
        this.client = new Client(UInt128.asBytes(clusterId), dev.difme.core.common.LedgerAddress.resolve(addresses));
        this.ledger = ledger;
    }

    @ConsistencyProfile(Consistency.STRICT)
    public String pending(UUID transferId, UUID debit, UUID credit, long amountMinor) {
        return submit(transferId, debit, credit, amountMinor, TransferFlags.PENDING, null);
    }

    @ConsistencyProfile(Consistency.STRICT)
    public String postPending(UUID transferId, UUID pendingId) {
        return submit(transferId, null, null, 0, TransferFlags.POST_PENDING_TRANSFER, pendingId);
    }

    @ConsistencyProfile(Consistency.STRICT)
    public String voidPending(UUID transferId, UUID pendingId) {
        return submit(transferId, null, null, 0, TransferFlags.VOID_PENDING_TRANSFER, pendingId);
    }

    @ConsistencyProfile(Consistency.STRICT)
    public String direct(UUID transferId, UUID debit, UUID credit, long amountMinor) {
        return submit(transferId, debit, credit, amountMinor, TransferFlags.NONE, null);
    }

    @Override
    @Timeout(2000)
    @ConsistencyProfile(Consistency.STRICT)
    public void move(UUID transferId, UUID debit, UUID credit, long amountMinor) {
        direct(transferId, debit, credit, amountMinor);
    }

    @Override
    @Timeout(2000)
    @ConsistencyProfile(Consistency.STRICT)
    public void openReserve(UUID account) {
        AccountBatch batch = new AccountBatch(1);
        batch.add();
        batch.setId(bytes(account));
        batch.setLedger(ledger);
        batch.setCode(ACCOUNT_CODE_OFFLINE);
        batch.setFlags(AccountFlags.DEBITS_MUST_NOT_EXCEED_CREDITS);
        CreateAccountResultBatch errors = client.createAccounts(batch);
        while (errors.next()) {
            if (errors.getResult() != CreateAccountResult.Exists) throw new IllegalStateException("ledger rejected account: " + errors.getResult().name());
        }
    }

    @Override
    @Timeout(2000)
    @ConsistencyProfile(Consistency.STRICT)
    public long available(UUID account) {
        IdBatch ids = new IdBatch(1);
        ids.add(bytes(account));
        AccountBatch a = client.lookupAccounts(ids);
        return a.next() ? a.getCreditsPosted().subtract(a.getDebitsPosted()).subtract(a.getDebitsPending()).longValueExact() : 0;
    }

    private String submit(UUID id, UUID debit, UUID credit, long amount, int flags, UUID pendingId) {
        TransferBatch batch = new TransferBatch(1);
        batch.add();
        batch.setId(bytes(id));
        if (debit != null) batch.setDebitAccountId(bytes(debit));
        if (credit != null) batch.setCreditAccountId(bytes(credit));
        if (pendingId != null) batch.setPendingId(bytes(pendingId));
        batch.setAmount(amount, 0L);
        batch.setLedger(ledger);
        batch.setCode(CODE_PAYMENT);
        batch.setFlags(flags);
        CreateTransferResultBatch errors = client.createTransfers(batch);
        while (errors.next()) {
            CreateTransferResult r = errors.getResult();
            if (r != CreateTransferResult.Exists) throw new LedgerRejected(r.name());
        }
        return id.toString();
    }

    private static byte[] bytes(UUID u) {
        return UInt128.asBytes(u.getLeastSignificantBits(), u.getMostSignificantBits());
    }

    void close(@Observes ShutdownEvent ev) {
        client.close();
    }

    public static final class LedgerRejected extends RuntimeException {
        public LedgerRejected(String reason) { super("ledger rejected transfer: " + reason); }
    }
}
