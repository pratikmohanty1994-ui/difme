package dev.difme.core.saga.lending;

import java.util.Comparator;
import java.util.List;

/**
 * The back-office collections queue (ADR-025): the last portfolio run's open cases, most urgent first (the strongest
 * action, then the most days past due, then the largest outstanding). Cured loans are left out; a loan with an open
 * promise to pay stays in the queue (its contact is paused) so the collector sees the promise and its date.
 */
public final class CollectionsQueue {
    private CollectionsQueue() {}

    public record Row(String loanId, String asset, String action, String promise, int dpd, long outstandingMinor,
                      Long promisedMinor, String promisedBy) {}

    public record View(String date, int open, long outstandingMinor, long grossNpaBps, List<Row> rows) {}

    static final Comparator<Collections.Case> URGENCY = Comparator
            .comparing((Collections.Case c) -> c.action().ordinal()).reversed()
            .thenComparing(Comparator.comparingInt(Collections.Case::dpd).reversed())
            .thenComparing(Comparator.comparingLong(Collections.Case::outstandingMinor).reversed())
            .thenComparing(Collections.Case::loanId);

    /** The queue from a run (an empty view before the first run). */
    public static View of(PortfolioRun.Output out) {
        if (out == null) return new View(null, 0, 0, 0, List.of());
        List<Row> rows = out.cases().stream().filter(c -> !c.cured()).sorted(URGENCY)
                .map(c -> new Row(c.loanId(), c.asset().name(), c.action().name(), c.promise().name(), c.dpd(), c.outstandingMinor(),
                        c.promised() == null ? null : c.promised().amountMinor(),
                        c.promised() == null ? null : c.promised().by().toString()))
                .toList();
        return new View(out.date().toString(), rows.size(), rows.stream().mapToLong(Row::outstandingMinor).sum(), out.grossNpaBps(), rows);
    }
}
