package dev.difme.core.saga.lending;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The daily run over the loan book (ADR-025): classify every loan (borrower-level when the policy says so: one NPA makes
 * all the borrower's loans NPAs), work out the provision each needs and the delta against what is already held, and the
 * collection case of every overdue loan. Pure: the book is read and the delta posted by the caller (FineractBook).
 */
public final class PortfolioRun {
    /** A promise to pay recorded against a loan, keyed by loan id. */
    public record Input(List<Irac.Loan> loans, Map<String, String> npaSince, Map<String, Collections.Promise> promises, long provisionHeldMinor) {}

    public record Output(LocalDate date, List<Irac.Result> results, List<Collections.Case> cases, Map<String, String> npaSince,
                         long provisionRequiredMinor, long provisionDeltaMinor, long grossNpaMinor, long bookMinor, CoLendingRun.Result coLending) {
        public Output(LocalDate date, List<Irac.Result> results, List<Collections.Case> cases, Map<String, String> npaSince,
                      long provisionRequiredMinor, long provisionDeltaMinor, long grossNpaMinor, long bookMinor) {
            this(date, results, cases, npaSince, provisionRequiredMinor, provisionDeltaMinor, grossNpaMinor, bookMinor, null);
        }

        /** The run with the day's co-lending pass attached. */
        public Output with(CoLendingRun.Result c) {
            return new Output(date, results, cases, npaSince, provisionRequiredMinor, provisionDeltaMinor, grossNpaMinor, bookMinor, c);
        }

        /** Gross NPA ratio in basis points of the book. */
        public long grossNpaBps() { return bookMinor == 0 ? 0 : grossNpaMinor * 10_000 / bookMinor; }
    }

    private final LendingPolicy p;
    private final Irac irac;
    private final Collections collections;

    public PortfolioRun(LendingPolicy p) {
        this.p = p;
        this.irac = new Irac(p);
        this.collections = new Collections(p);
    }

    public Output run(Input in, LocalDate today) {
        // first pass: account-level, to find NPA borrowers
        Map<String, Irac.Loan> loans = new HashMap<>();
        Set<String> npaBorrowers = new HashSet<>();
        for (Irac.Loan l0 : in.loans()) {
            String s = in.npaSince().get(l0.id());
            Irac.Loan l = new Irac.Loan(l0.id(), l0.borrower(), l0.outstandingMinor(), l0.securityValueMinor(), l0.dpd(),
                    s == null ? l0.npaSince() : LocalDate.parse(s), l0.identifiedLoss());
            loans.put(l.id(), l);
            if (irac.classify(l, today).asset().npa()) npaBorrowers.add(l.borrower());
        }
        List<Irac.Result> results = new ArrayList<>();
        List<Collections.Case> cases = new ArrayList<>();
        Map<String, String> since = new HashMap<>();
        long required = 0, gnpa = 0, book = 0;
        for (Irac.Loan l0 : in.loans()) {
            Irac.Loan l = loans.get(l0.id());
            Irac.Result r = irac.classify(l, today, p.irac().borrowerLevel() && npaBorrowers.contains(l.borrower()));
            results.add(r);
            if (r.npaSince() != null) since.put(r.id(), r.npaSince().toString());
            required += r.provisionMinor();
            book += l.outstandingMinor();
            if (r.asset().npa()) gnpa += l.outstandingMinor();
            if (l.dpd() > 0 || r.asset().npa() || in.promises().containsKey(l.id())) {
                Collections.Case c = collections.assess(l.id(), r.asset(), l.dpd(), l.outstandingMinor(), l.securityValueMinor(), in.promises().get(l.id()), today);
                if (c.action() != Collections.Action.NONE || c.promise() != Collections.PromiseState.NONE) cases.add(c);
            }
        }
        return new Output(today, results, cases, since, required, required - in.provisionHeldMinor(), gnpa, book);
    }
}
