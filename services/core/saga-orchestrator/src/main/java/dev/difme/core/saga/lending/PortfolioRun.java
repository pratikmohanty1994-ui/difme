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
    public record Input(List<Irac.Loan> loans, Map<String, String> npaSince, Map<String, Collections.Promise> promises, long provisionHeldMinor,
                        AssetState assets) {
        public Input {
            assets = assets == null ? AssetState.EMPTY : assets;
        }

        public Input(List<Irac.Loan> loans, Map<String, String> npaSince, Map<String, Collections.Promise> promises, long provisionHeldMinor) {
            this(loans, npaSince, promises, provisionHeldMinor, null);
        }
    }

    /** A loan to charge off today: its outstanding and the provision held for it (used by the write-off). */
    public record ChargeOff(String loanId, long outstandingMinor, long provisionMinor) {}

    public record Output(LocalDate date, List<Irac.Result> results, List<Collections.Case> cases, Map<String, String> npaSince,
                         long provisionRequiredMinor, long provisionDeltaMinor, long grossNpaMinor, long bookMinor, CoLendingRun.Result coLending,
                         List<ChargeOff> chargeOffs, long recoveredMinor, AssetState assets) {
        public Output {
            chargeOffs = chargeOffs == null ? List.of() : chargeOffs;
            assets = assets == null ? AssetState.EMPTY : assets;
        }

        public Output(LocalDate date, List<Irac.Result> results, List<Collections.Case> cases, Map<String, String> npaSince,
                      long provisionRequiredMinor, long provisionDeltaMinor, long grossNpaMinor, long bookMinor, CoLendingRun.Result coLending) {
            this(date, results, cases, npaSince, provisionRequiredMinor, provisionDeltaMinor, grossNpaMinor, bookMinor, coLending, null, 0, null);
        }

        public Output(LocalDate date, List<Irac.Result> results, List<Collections.Case> cases, Map<String, String> npaSince,
                      long provisionRequiredMinor, long provisionDeltaMinor, long grossNpaMinor, long bookMinor) {
            this(date, results, cases, npaSince, provisionRequiredMinor, provisionDeltaMinor, grossNpaMinor, bookMinor, null);
        }

        /** The run with the day's co-lending pass attached. */
        public Output with(CoLendingRun.Result c) {
            return new Output(date, results, cases, npaSince, provisionRequiredMinor, provisionDeltaMinor, grossNpaMinor, bookMinor, c,
                    chargeOffs, recoveredMinor, assets);
        }

        /**
         * This run with some loans re-read since (a refresh, ADR-025 loan events): their classes and cases replace this
         * run's; a loan the refresh no longer has (repaid, closed) leaves the queue. The totals stay the daily run's.
         */
        public Output refreshed(java.util.Collection<String> loanIds, Output partial) {
            java.util.Set<String> ids = java.util.Set.copyOf(loanIds);
            List<Irac.Result> rs = new ArrayList<>(results.stream().filter(r -> !ids.contains(r.id())).toList());
            rs.addAll(partial.results());
            List<Collections.Case> cs = new ArrayList<>(cases.stream().filter(c -> !ids.contains(c.loanId())).toList());
            cs.addAll(partial.cases());
            return new Output(date, List.copyOf(rs), List.copyOf(cs), npaSince, provisionRequiredMinor, provisionDeltaMinor, grossNpaMinor, bookMinor,
                    coLending, chargeOffs, recoveredMinor, assets);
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
        Map<String, String> restructured = new HashMap<>();
        for (Irac.Loan l0 : in.loans()) {
            String s = in.npaSince().get(l0.id());
            LocalDate npaSince = s == null ? l0.npaSince() : LocalDate.parse(s);
            String r = in.assets().restructuredOn().get(l0.id());
            if (r != null && today.isBefore(LocalDate.parse(r).plusMonths(p.restructuring().specifiedPeriodMonths()))) {
                // restructured, in its specified period: an NPA, aged from its NPA date (or the restructuring, if it was standard)
                restructured.put(l0.id(), r);
                if (npaSince == null || npaSince.isAfter(LocalDate.parse(r))) npaSince = LocalDate.parse(r);
            }
            Irac.Loan l = new Irac.Loan(l0.id(), l0.borrower(), l0.outstandingMinor(), l0.securityValueMinor(), l0.dpd(),
                    npaSince, l0.identifiedLoss() || in.assets().lossIdentified().contains(l0.id()), l0.chargedOff());
            loans.put(l.id(), l);
            if (irac.classify(l, today, restructured.containsKey(l.id())).asset().npa()) npaBorrowers.add(l.borrower());
        }
        List<Irac.Result> results = new ArrayList<>();
        List<Collections.Case> cases = new ArrayList<>();
        Map<String, String> since = new HashMap<>();
        long required = 0, gnpa = 0, book = 0, used = 0, recovered = 0;
        List<ChargeOff> chargeOffs = new ArrayList<>();
        Map<String, Long> writtenOff = new HashMap<>();
        for (Irac.Loan l0 : in.loans()) {
            Irac.Loan l = loans.get(l0.id());
            Irac.Result r = irac.classify(l, today, restructured.containsKey(l.id()) || p.irac().borrowerLevel() && npaBorrowers.contains(l.borrower()));
            results.add(r);
            if (r.npaSince() != null) since.put(r.id(), r.npaSince().toString());
            if (l.chargedOff()) {
                // written off: out of the book; a lower balance than last seen is a recovery
                Long before = in.assets().writtenOff().get(l.id());
                if (before != null && before > l.outstandingMinor()) recovered += before - l.outstandingMinor();
                writtenOff.put(l.id(), l.outstandingMinor());
            } else if (p.writeOff().chargesOff(r.asset())) {
                // charged off today: its provision is used by the write-off, not held any more
                chargeOffs.add(new ChargeOff(l.id(), l.outstandingMinor(), r.provisionMinor()));
                used += r.provisionMinor();
                writtenOff.put(l.id(), l.outstandingMinor());
            } else {
                required += r.provisionMinor();
                book += l.outstandingMinor();
                if (r.asset().npa()) gnpa += l.outstandingMinor();
            }
            if (l.dpd() > 0 || r.asset().npa() || in.promises().containsKey(l.id())) {
                Collections.Case c = collections.assess(l.id(), r.asset(), l.dpd(), l.outstandingMinor(), l.securityValueMinor(), in.promises().get(l.id()), today);
                if (c.action() != Collections.Action.NONE || c.promise() != Collections.PromiseState.NONE) cases.add(c);
            }
        }
        // the provision used by today's write-offs leaves the reserve with them, so it is not reversed into income
        long held = Math.max(0, in.provisionHeldMinor() - used);
        var loss = new java.util.HashSet<>(in.assets().lossIdentified());
        loss.removeAll(writtenOff.keySet());   // done with once written off
        // a restructuring past its specified period, or of a loan no longer in the book, is done with
        AssetState assets = new AssetState(loss, writtenOff, restructured);
        return new Output(today, results, cases, since, required, required - held, gnpa, book, null, List.copyOf(chargeOffs), recovered, assets);
    }
}
