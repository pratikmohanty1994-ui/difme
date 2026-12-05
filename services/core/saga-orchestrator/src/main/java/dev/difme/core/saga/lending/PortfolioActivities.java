package dev.difme.core.saga.lending;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;

/** The run against Fineract. */
public final class PortfolioActivities implements PortfolioWorkflow.Activities {
    private final LendingPolicy configured;
    private final FineractBook.Api api;
    private final String currency;
    private LendingPolicy policy;
    private FineractBook book;

    public PortfolioActivities(LendingPolicy policy, FineractBook.Api api, String currency) {
        this.configured = policy;
        this.api = api;
        this.currency = currency;
    }

    @Override
    public PortfolioRun.Output runDay(String date, PortfolioWorkflow.State s) {
        LocalDate today = LocalDate.parse(date);
        try {
            // GL ids by code, read each run: accounts created after the worker started are picked up
            policy = configured.glCodes().isEmpty() ? configured : configured.resolved(FineractBook.glIds(api));
            book = new FineractBook(api, policy.gl());
            var read = book.read(today);
            var loans = read.loans();
            Map<String, Collections.Promise> promises = new HashMap<>(s.promises());
            // a promise is kept once the loan is no longer overdue (Fineract applies the payment to the arrears first)
            for (var l : loans) {
                Collections.Promise p = promises.get(l.id());
                if (p != null && l.dpd() == 0) promises.put(l.id(), new Collections.Promise(p.amountMinor(), p.by(), p.amountMinor()));
            }
            PortfolioRun.Output out = new PortfolioRun(policy).run(new PortfolioRun.Input(loans, s.npaSince(), promises, s.provisionHeldMinor()), today);
            var provisionGl = policy.gl().provisionReserve();
            if (!book.postedToday(provisionGl, today).contains("IRAC-" + date))   // a retried run does not post twice
                book.postProvision(out.provisionDeltaMinor(), currency, today, "IRAC-" + date);
            return out.with(coLend(read, s.coLending(), today));
        } catch (java.io.IOException e) {
            throw new IllegalStateException("portfolio run: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Splits the day's new repayments on co-lent loans and posts each partner's share (skipping what a retry already posted). */
    CoLendingRun.Result coLend(FineractBook.Book read, CoLendingRun.State before, LocalDate today) throws java.io.IOException, InterruptedException {
        Map<String, java.util.List<FineractBook.Repayment>> repayments = new HashMap<>();
        for (var e : read.funds().entrySet())
            if (policy.coLending().partners().containsKey(e.getValue())) repayments.put(e.getKey(), book.repayments(e.getKey()));
        CoLendingRun.Result r = new CoLendingRun(policy).plan(read.funds(), repayments, before);
        var done = r.postings().isEmpty() ? java.util.Set.<String>of() : book.postedToday(policy.gl().partnerPayable(), today);
        for (var p : r.postings())
            if (!done.contains(p.reference()))
                book.postPartnerShare(p.amountMinor(), currency, today, p.reference(), "co-lending " + p.partner() + " share of repayment " + p.repaymentId()
                        + " on loan " + p.loanId());
        return r;
    }

}
