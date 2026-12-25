package dev.difme.core.cmd.saga;

import com.tigerbeetle.AccountBatch;
import com.tigerbeetle.Client;
import com.tigerbeetle.CreateAccountResult;
import com.tigerbeetle.CreateAccountResultBatch;
import com.tigerbeetle.UInt128;
import dev.difme.core.common.process.AccountActivities;
import dev.difme.core.common.process.ProvisioningInput;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;

/** Account steps for AccountProvisioningWorkflow. Limits come from the DMN business config via process-gateway. */
@ApplicationScoped
public class AccountActivitiesImpl implements AccountActivities {
    public static final int ACCOUNT_CODE_CUSTOMER = 10;

    @RegisterRestClient(configKey = "process-gateway")
    @Path("/v1/decisions/payment-limits")
    public interface LimitsClient {
        record LimitRequest(String channel, String riskLevel) {}
        record LimitResponse(long dailyLimitMinor) {}
        @POST LimitResponse evaluate(LimitRequest r);
    }

    private final Client client;
    private final int ledger;
    @Inject @RestClient LimitsClient limits;
    @Inject EntityManager em;

    public AccountActivitiesImpl(@ConfigProperty(name = "difme.tigerbeetle.cluster-id") long clusterId,
                                 @ConfigProperty(name = "difme.tigerbeetle.addresses") String addresses,
                                 @ConfigProperty(name = "difme.tigerbeetle.ledger") int ledger) {
        this.client = new Client(UInt128.asBytes(clusterId), dev.difme.core.common.LedgerAddress.resolve(addresses));
        this.ledger = ledger;
    }

    @Override
    public long dailyLimit(String channel, String riskLevel) {
        return limits.evaluate(new LimitsClient.LimitRequest(channel, riskLevel)).dailyLimitMinor();
    }

    @Override
    public String createLedgerAccount(ProvisioningInput in, long dailyLimitMinor) {
        return open(in, com.tigerbeetle.AccountFlags.NONE);
    }

    /** A customer's wallet account: the ledger itself refuses to let it pay more than it holds. */
    public String openWallet(ProvisioningInput in) {
        return open(in, com.tigerbeetle.AccountFlags.DEBITS_MUST_NOT_EXCEED_CREDITS);
    }

    private String open(ProvisioningInput in, int flags) {
        UUID id = dev.difme.core.common.LedgerAccounts.idOf(in.businessKey());
        AccountBatch batch = new AccountBatch(1);
        batch.add();
        batch.setId(UInt128.asBytes(id.getLeastSignificantBits(), id.getMostSignificantBits()));
        batch.setLedger(ledger);
        batch.setCode(ACCOUNT_CODE_CUSTOMER);
        batch.setFlags(flags);
        CreateAccountResultBatch errors = client.createAccounts(batch);
        while (errors.next()) {
            CreateAccountResult r = errors.getResult();
            if (r != CreateAccountResult.Exists) throw new IllegalStateException("ledger rejected account: " + r.name());
        }
        register(id.toString(), in);
        return id.toString();
    }

    /** The account master bulk files are checked against (ADR-011); a risk level nobody assessed counts as high. */
    private void register(String id, ProvisioningInput in) {
        String currency = in.currency() == null || in.currency().isBlank() ? "INR" : in.currency().toUpperCase(java.util.Locale.ROOT);
        String risk = in.riskLevel() != null && java.util.Set.of("LOW", "MEDIUM", "HIGH").contains(in.riskLevel()) ? in.riskLevel() : "HIGH";
        QuarkusTransaction.requiringNew().run(() -> {
            em.createNativeQuery("INSERT INTO bulk_ref.account (account_id, currency, risk_level) VALUES (?1, ?2, ?3) ON CONFLICT (account_id) DO UPDATE SET risk_level = excluded.risk_level")
                    .setParameter(1, id).setParameter(2, currency).setParameter(3, risk).executeUpdate();
            em.createNativeQuery("INSERT INTO bulk_ref.account_status (account_id, status) VALUES (?1, 'ACTIVE') ON CONFLICT (account_id) DO NOTHING").setParameter(1, id).executeUpdate();
        });
    }
}
