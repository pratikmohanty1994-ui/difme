package dev.difme.core.saga.lending;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;

/** The run against Fineract. */
public final class PortfolioActivities implements PortfolioWorkflow.Activities {
    private final LendingPolicy policy;
    private final FineractBook book;
    private final String currency;

    public PortfolioActivities(LendingPolicy policy, FineractBook book, String currency) {
        this.policy = policy;
        this.book = book;
        this.currency = currency;
    }

    @Override
    public PortfolioRun.Output runDay(String date, PortfolioWorkflow.State s) {
        LocalDate today = LocalDate.parse(date);
        try {
            var loans = book.loans(today);
            Map<String, Collections.Promise> promises = new HashMap<>(s.promises());
            // a promise is kept once the loan is no longer overdue (Fineract applies the payment to the arrears first)
            for (var l : loans) {
                Collections.Promise p = promises.get(l.id());
                if (p != null && l.dpd() == 0) promises.put(l.id(), new Collections.Promise(p.amountMinor(), p.by(), p.amountMinor()));
            }
            PortfolioRun.Output out = new PortfolioRun(policy).run(new PortfolioRun.Input(loans, s.npaSince(), promises, s.provisionHeldMinor()), today);
            book.postProvision(out.provisionDeltaMinor(), currency, today, "IRAC-" + date);
            return out;
        } catch (java.io.IOException e) {
            throw new IllegalStateException("portfolio run: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
