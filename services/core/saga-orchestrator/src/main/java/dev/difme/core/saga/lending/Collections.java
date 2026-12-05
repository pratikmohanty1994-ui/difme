package dev.difme.core.saga.lending;

import java.time.LocalDate;

/**
 * Collections (ADR-025): each overdue loan sits in the queue its bucket maps to (policy: SMA-0 reminder, SMA-1 tele-call,
 * SMA-2 field visit, NPA legal). A promise to pay holds escalation until its date plus the grace days; kept (paid at
 * least the promised amount) it closes, broken it escalates one step. A loan at DPD 0 is cured and leaves the queue.
 * Legal action on a secured NPA at or over the policy amount is SARFAESI, otherwise a civil / Lok Adalat route.
 */
public final class Collections {
    public enum Action { NONE, REMINDER, TELE_CALL, FIELD_VISIT, LEGAL, SARFAESI }

    public record Promise(long amountMinor, LocalDate by, long paidSinceMinor) {}

    public enum PromiseState { NONE, ACTIVE, KEPT, BROKEN }

    /** A loan's collection case; dpd, outstanding and the promise ride along for the back-office queue. */
    public record Case(String loanId, Irac.Asset asset, Action action, PromiseState promise, boolean cured, int dpd,
                       long outstandingMinor, Promise promised) {}

    private final LendingPolicy p;

    public Collections(LendingPolicy p) { this.p = p; }

    public Case assess(String loanId, Irac.Asset asset, int dpd, long outstandingMinor, long securityValueMinor, Promise promise, LocalDate today) {
        if (dpd == 0 && !asset.npa()) return new Case(loanId, asset, Action.NONE, promise == null ? PromiseState.NONE : PromiseState.KEPT, true, dpd, outstandingMinor, promise);
        Action base = Action.valueOf(p.collections().actions().getOrDefault(asset.bucket(), "NONE"));
        if (base == Action.LEGAL && securityValueMinor > 0 && outstandingMinor >= p.collections().sarfaesiMinOutstandingMinor()) base = Action.SARFAESI;
        PromiseState ps = PromiseState.NONE;
        if (promise != null) {
            if (promise.paidSinceMinor() >= promise.amountMinor()) ps = PromiseState.KEPT;
            else if (today.isAfter(promise.by().plusDays(p.collections().ptpGraceDays()))) ps = PromiseState.BROKEN;
            else ps = PromiseState.ACTIVE;
        }
        Action a = switch (ps) {
            case ACTIVE -> Action.NONE;            // contact paused while a promise is open
            case BROKEN -> escalate(base);
            default -> base;
        };
        return new Case(loanId, asset, a, ps, false, dpd, outstandingMinor, promise);
    }

    static Action escalate(Action a) {
        return switch (a) {
            case NONE, REMINDER -> Action.TELE_CALL;
            case TELE_CALL -> Action.FIELD_VISIT;
            case FIELD_VISIT -> Action.LEGAL;
            default -> a;
        };
    }
}
