package dev.difme.core.saga.lending;

import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.workflow.Workflow;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;
import dev.difme.core.saga.lending.PortfolioWorkflow.Payout;

public class PortfolioWorkflowImpl implements PortfolioWorkflow {
    static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");
    private final Activities act = Workflow.newActivityStub(Activities.class, ActivityOptions.newBuilder()
            .setStartToCloseTimeout(Duration.ofMinutes(30)).setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(10).build()).build());
    private final Map<String, Collections.Promise> promises = new HashMap<>();
    private final Settlement settlement = Workflow.newActivityStub(Settlement.class, ActivityOptions.newBuilder()
            .setStartToCloseTimeout(Duration.ofMinutes(5)).setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(10).build()).build());
    private PortfolioRun.Output last;
    private AssetState assets = AssetState.EMPTY;
    private final java.util.Set<String> changed = new java.util.TreeSet<>();
    private final Refresh refresher = Workflow.newActivityStub(Refresh.class, ActivityOptions.newBuilder()
            .setStartToCloseTimeout(Duration.ofMinutes(2)).setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(3).build()).build());
    private final dev.difme.core.common.process.AccountActivities accounts = Workflow.newActivityStub(dev.difme.core.common.process.AccountActivities.class,
            ActivityOptions.newBuilder().setTaskQueue(dev.difme.core.common.process.AccountActivities.TASK_QUEUE)
                    .setStartToCloseTimeout(Duration.ofSeconds(30)).setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(10).build()).build());

    @Override
    public void run(State s) {
        State st = s == null ? new State(Map.of(), Map.of(), 0, null) : s;
        promises.putAll(st.promises());
        assets = st.assets();
        // the restructurings the run itself saw (a dropped one is done with); others arrived while it ran
        java.util.Set<String> runRestructured = java.util.Set.copyOf(assets.restructuredOn().keySet());
        last = st.last();
        LocalDate today = LocalDate.ofInstant(java.time.Instant.ofEpochMilli(Workflow.currentTimeMillis()), ZONE);
        PortfolioRun.Output out = act.runDay(today.toString(), new State(st.npaSince(), Map.copyOf(promises), st.provisionHeldMinor(), null, st.coLending(), assets));
        // what was signalled while the run was going is kept for the next one
        for (String id : assets.lossIdentified()) if (!out.assets().writtenOff().containsKey(id)) out = withAssets(out, out.assets().withLoss(id));
        for (var e : assets.restructuredOn().entrySet())
            if (!out.assets().restructuredOn().containsKey(e.getKey()) && !runRestructured.contains(e.getKey()))
                out = withAssets(out, out.assets().withRestructured(e.getKey(), e.getValue()));
        assets = out.assets();
        last = out;
        CoLendingRun.State coLending = out.coLending() == null ? st.coLending() : out.coLending().state();
        if (Workflow.getVersion("co-lending-settlement", Workflow.DEFAULT_VERSION, 1) >= 1 && out.coLending() != null) {
            coLending = settle(coLending, out.coLending().payableMinor(), today);
        }
        // promises past their outcome (kept or broken) are done with
        out.cases().forEach(c -> { if (c.promise() == Collections.PromiseState.KEPT || c.promise() == Collections.PromiseState.BROKEN) promises.remove(c.loanId()); });
        long next = today.plusDays(1).atTime(1, 0).atZone(ZONE).toInstant().toEpochMilli();
        if (Workflow.getVersion("loan-events-refresh", Workflow.DEFAULT_VERSION, 1) >= 1) {
            // until the next run, loans Fineract reports changed are re-read for the queue (batched over 30 s; at most
            // 500 refreshes a day, so the history stays bounded)
            for (int n = 0; n < 500; n++) {
                long left = next - Workflow.currentTimeMillis();
                if (left <= 0 || !Workflow.await(Duration.ofMillis(left), () -> !changed.isEmpty())) break;
                Workflow.sleep(Duration.ofSeconds(30));
                var ids = java.util.List.copyOf(changed);
                changed.clear();
                try {
                    last = last.refreshed(ids, refresher.refresh(ids, new State(out.npaSince(), Map.copyOf(promises), 0, null, null, assets)));
                } catch (io.temporal.failure.ActivityFailure e) {
                    // the queue stays as it was; the next daily run reads every loan anyway
                }
            }
        }
        Workflow.sleep(Duration.ofMillis(Math.max(0, next - Workflow.currentTimeMillis())));
        Workflow.continueAsNew(new State(out.npaSince(), Map.copyOf(promises), out.provisionRequiredMinor(), out, coLending, assets));
    }

    /**
     * ADR-025: each partner's payable (carried plus today's net) is paid out of escrow as a transfer through cmd-svc (the
     * payment saga, with its own payment record, fraud and rate checks; one per partner and day, its Idempotency-Key a
     * UUIDv7 derived from the workflow clock); a completed transfer is booked in Fineract and clears the carry. A
     * rejected or compensated transfer, a negative balance or a partner without settlement accounts carries to the
     * next day.
     */
    private CoLendingRun.State settle(CoLendingRun.State s, Map<String, Long> today, LocalDate date) {
        Map<String, Long> due = new java.util.TreeMap<>(s.unsettled());
        today.forEach((k, v) -> due.merge(k, v, Long::sum));
        due.values().removeIf(v -> v == 0);
        if (Workflow.getVersion("co-lending-accounts", Workflow.DEFAULT_VERSION, 1) >= 1 && due.values().stream().anyMatch(v -> v > 0)) {
            // the escrow and partner settlement accounts, created in the ledger (idempotent: the id derives from the key)
            for (String key : settlement.ledgerAccounts())
                accounts.createLedgerAccount(new dev.difme.core.common.process.ProvisioningInput(null, key, "SETTLEMENT", "INR", "LOW"), 0);
        }
        for (String partner : due.entrySet().stream().filter(e -> e.getValue() > 0).map(Map.Entry::getKey).toList()) {
            long amount = due.get(partner);
            String reference = "COLEND-SETTLE-" + partner + "-" + date;
            String key = dev.difme.core.common.Uuid7.derived(java.time.Instant.ofEpochMilli(Workflow.currentTimeMillis()), reference.hashCode()).toString();
            Payout p = settlement.pay(key, partner, amount, reference);
            if (p == null || p.paymentId() == null) continue;           // no settlement accounts, or rejected: carried
            String status = p.status();
            for (int i = 0; i < 120 && !DONE.contains(String.valueOf(status)); i++) {
                Workflow.sleep(Duration.ofSeconds(30));
                status = settlement.status(p.paymentId());
            }
            if (!"COMPLETED".equals(status)) continue;
            settlement.book(partner, amount, date.toString(), reference, p.paymentId());
            due.remove(partner);
        }
        return s.withUnsettled(due);
    }

    static final java.util.Set<String> DONE = java.util.Set.of("COMPLETED", "COMPENSATED", "REJECTED");

    @Override
    public void promise(String loanId, long amountMinor, String byDate) {
        promises.put(loanId, new Collections.Promise(amountMinor, LocalDate.parse(byDate), 0));
    }

    @Override
    public void identifyLoss(String loanId) {
        assets = assets.withLoss(loanId);
    }

    @Override
    public void loansChanged(java.util.List<String> loanIds) {
        if (loanIds != null) for (String id : loanIds) if (id != null && id.matches("[0-9]{1,18}")) changed.add(id);
    }

    @Override
    public void restructured(String loanId, String date) {
        assets = assets.withRestructured(loanId, date);
    }

    private static PortfolioRun.Output withAssets(PortfolioRun.Output o, AssetState a) {
        return new PortfolioRun.Output(o.date(), o.results(), o.cases(), o.npaSince(), o.provisionRequiredMinor(), o.provisionDeltaMinor(),
                o.grossNpaMinor(), o.bookMinor(), o.coLending(), o.chargeOffs(), o.recoveredMinor(), a);
    }

    @Override
    public PortfolioRun.Output last() { return last; }
}
