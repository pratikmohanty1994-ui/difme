package dev.difme.core.saga.lending;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The daily co-lending pass (ADR-025): for every loan whose Fineract fund names a co-lending partner, each new
 * repayment is split by {@link CoLending#allocate} and the partner's share (principal by share, interest at the
 * partner's rate) is posted from co-lending clearing to the partner payable; a repayment reversed in Fineract after it
 * was posted is reversed the same way. The payable is what the originator, which collects, owes the partner and settles
 * from the escrow account.
 *
 * <p>Fineract's loan transaction ids only grow, so the state is a watermark per loan (the highest repayment id posted)
 * and the repayments already reversed. Pure: the caller reads the book and posts.
 */
public final class CoLendingRun {
    /** One journal to post: a partner's share of one repayment, negative for a reversal. */
    public record Posting(String loanId, String repaymentId, String partner, long amountMinor, String reference) {}

    /**
     * Watermarks (loan id to highest repayment id posted), the "loan:repayment" keys already reversed, and each partner's
     * payable not yet paid out of escrow (carried until a pay-out completes).
     */
    public record State(Map<String, Long> posted, Set<String> reversed, Map<String, Long> unsettled) {
        public static final State EMPTY = new State(Map.of(), Set.of(), Map.of());
        public State {
            posted = posted == null ? Map.of() : posted;
            reversed = reversed == null ? Set.of() : reversed;
            unsettled = unsettled == null ? Map.of() : unsettled;
        }

        public State(Map<String, Long> posted, Set<String> reversed) { this(posted, reversed, null); }

        public State withUnsettled(Map<String, Long> u) { return new State(posted, reversed, Map.copyOf(u)); }
    }

    /** The day's postings, the state after them and the net movement of each partner's payable. */
    public record Result(List<Posting> postings, State state, Map<String, Long> payableMinor) {}

    private final LendingPolicy p;
    private final CoLending cl;

    public CoLendingRun(LendingPolicy p) {
        this.p = p;
        this.cl = new CoLending(p);
    }

    /**
     * @param funds      loan id to its Fineract fund; loans whose fund is no partner are not co-lent
     * @param repayments loan id to its repayments (read only for co-lent loans)
     */
    public Result plan(Map<String, String> funds, Map<String, List<FineractBook.Repayment>> repayments, State before) {
        Map<String, Long> posted = new HashMap<>(before.posted());
        Set<String> reversed = new TreeSet<>(before.reversed());
        List<Posting> out = new ArrayList<>();
        Map<String, Long> payable = new HashMap<>();
        for (var e : new java.util.TreeMap<>(funds).entrySet()) {
            CoLending.Arrangement a = p.coLending().partners().get(e.getValue());
            if (a == null) continue;
            String loan = e.getKey();
            long mark = posted.getOrDefault(loan, 0L), next = mark;
            for (FineractBook.Repayment r : repayments.getOrDefault(loan, List.of())) {
                long id = Long.parseLong(r.id());
                String key = loan + ":" + r.id();
                if (id > mark) {
                    next = Math.max(next, id);
                    if (r.reversed()) continue;   // undone before it was ever posted
                    long share = cl.allocate(a, r.principalMinor(), r.interestMinor()).partnerTotal();
                    if (share == 0) continue;
                    out.add(new Posting(loan, r.id(), a.partner(), share, "COLEND-" + loan + "-" + r.id()));
                    payable.merge(a.partner(), share, Long::sum);
                } else if (r.reversed() && reversed.add(key)) {
                    long share = cl.allocate(a, r.principalMinor(), r.interestMinor()).partnerTotal();
                    if (share == 0) continue;
                    out.add(new Posting(loan, r.id(), a.partner(), -share, "COLEND-REV-" + loan + "-" + r.id()));
                    payable.merge(a.partner(), -share, Long::sum);
                }
            }
            if (next > 0) posted.put(loan, next);
        }
        return new Result(out, new State(Map.copyOf(posted), Set.copyOf(reversed), before.unsettled()), Map.copyOf(payable));
    }
}
