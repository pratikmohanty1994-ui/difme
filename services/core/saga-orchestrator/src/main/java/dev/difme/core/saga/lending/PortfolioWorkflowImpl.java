package dev.difme.core.saga.lending;

import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.workflow.Workflow;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;

public class PortfolioWorkflowImpl implements PortfolioWorkflow {
    static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");
    private final Activities act = Workflow.newActivityStub(Activities.class, ActivityOptions.newBuilder()
            .setStartToCloseTimeout(Duration.ofMinutes(30)).setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(10).build()).build());
    private final Map<String, Collections.Promise> promises = new HashMap<>();
    private PortfolioRun.Output last;

    @Override
    public void run(State s) {
        State st = s == null ? new State(Map.of(), Map.of(), 0, null) : s;
        promises.putAll(st.promises());
        last = st.last();
        LocalDate today = LocalDate.ofInstant(java.time.Instant.ofEpochMilli(Workflow.currentTimeMillis()), ZONE);
        PortfolioRun.Output out = act.runDay(today.toString(), new State(st.npaSince(), Map.copyOf(promises), st.provisionHeldMinor(), null, st.coLending()));
        last = out;
        // promises past their outcome (kept or broken) are done with
        out.cases().forEach(c -> { if (c.promise() == Collections.PromiseState.KEPT || c.promise() == Collections.PromiseState.BROKEN) promises.remove(c.loanId()); });
        long next = today.plusDays(1).atTime(1, 0).atZone(ZONE).toInstant().toEpochMilli();
        Workflow.sleep(Duration.ofMillis(Math.max(0, next - Workflow.currentTimeMillis())));
        Workflow.continueAsNew(new State(out.npaSince(), Map.copyOf(promises), out.provisionRequiredMinor(), out,
                out.coLending() == null ? st.coLending() : out.coLending().state()));
    }

    @Override
    public void promise(String loanId, long amountMinor, String byDate) {
        promises.put(loanId, new Collections.Promise(amountMinor, LocalDate.parse(byDate), 0));
    }

    @Override
    public PortfolioRun.Output last() { return last; }
}
