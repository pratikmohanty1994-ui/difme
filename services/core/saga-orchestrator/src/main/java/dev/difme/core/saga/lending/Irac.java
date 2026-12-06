package dev.difme.core.saga.lending;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;

/**
 * RBI income recognition, asset classification and provisioning (IRAC), per the lending policy:
 * standard loans are flagged SMA-0 / 1 / 2 by days past due; past the SMA-2 bound a loan is an NPA, sub-standard for
 * its first months as an NPA, then doubtful (D1, D2, D3 by age), or loss when so identified. Interest on an NPA is not
 * recognised as income (accrual stops and unrealised interest is reversed). An NPA is upgraded only when every
 * overdue amount is paid (DPD 0), not when the DPD merely falls under the bound.
 */
public final class Irac {
    public enum Asset { STANDARD, SMA_0, SMA_1, SMA_2, SUBSTANDARD, DOUBTFUL_1, DOUBTFUL_2, DOUBTFUL_3, LOSS;
        public boolean npa() { return ordinal() >= SUBSTANDARD.ordinal(); }
        /** The collection bucket the policy maps to an action. */
        public String bucket() { return npa() ? "NPA" : name(); }
    }

    /** One loan on the run date. {@code npaSince} is the date it became an NPA (null if it never was / was upgraded). */
    public record Loan(String id, String borrower, long outstandingMinor, long securityValueMinor, int dpd, LocalDate npaSince, boolean identifiedLoss,
                       boolean chargedOff) {
        public Loan(String id, String borrower, long outstandingMinor, long securityValueMinor, int dpd, LocalDate npaSince, boolean identifiedLoss) {
            this(id, borrower, outstandingMinor, securityValueMinor, dpd, npaSince, identifiedLoss, false);
        }
    }

    /** The loan's class, its provision and whether interest may accrue; {@code npaSince} carried for the next run. */
    public record Result(String id, Asset asset, long provisionMinor, boolean accrueInterest, LocalDate npaSince) {}

    private final LendingPolicy p;

    public Irac(LendingPolicy p) { this.p = p; }

    public Result classify(Loan l, LocalDate today) {
        return classify(l, today, false);
    }

    /** {@code borrowerNpa}: another loan of the same borrower is an NPA (borrower-level classification). */
    public Result classify(Loan l, LocalDate today, boolean borrowerNpa) {
        var c = p.irac();
        LocalDate since = l.npaSince();
        // charged off (written off): out of the book, its provision already used; recoveries only
        if (l.chargedOff()) return new Result(l.id(), Asset.LOSS, 0, false, since == null ? today : since);
        boolean npa = l.dpd() > c.sma2MaxDpd() || (since != null && l.dpd() > 0) || borrowerNpa || l.identifiedLoss();
        if (!npa) {
            Asset a = l.dpd() == 0 ? Asset.STANDARD : l.dpd() <= c.sma0MaxDpd() ? Asset.SMA_0 : l.dpd() <= c.sma1MaxDpd() ? Asset.SMA_1 : Asset.SMA_2;
            return new Result(l.id(), a, bps(l.outstandingMinor(), p.provisionBps("STANDARD")), true, null);
        }
        if (since == null) since = l.dpd() > c.sma2MaxDpd() ? today.minusDays(l.dpd() - c.sma2MaxDpd() - 1L) : today;
        long months = ChronoUnit.MONTHS.between(since, today);
        Asset a = l.identifiedLoss() ? Asset.LOSS : months < c.substandardMaxMonths() ? Asset.SUBSTANDARD
                : months < c.doubtful1MaxMonths() ? Asset.DOUBTFUL_1 : months < c.doubtful2MaxMonths() ? Asset.DOUBTFUL_2 : Asset.DOUBTFUL_3;
        return new Result(l.id(), a, provision(a, l), false, since);
    }

    /** Provision for an NPA: secured and unsecured portions at their rates (the unsecured part of a doubtful loan in full). */
    long provision(Asset a, Loan l) {
        long secured = Math.min(l.outstandingMinor(), Math.max(0, l.securityValueMinor())), unsecured = l.outstandingMinor() - secured;
        return switch (a) {
            case LOSS -> bps(l.outstandingMinor(), p.provisionBps("LOSS"));
            case SUBSTANDARD -> secured == l.outstandingMinor() ? bps(l.outstandingMinor(), p.provisionBps("SUBSTANDARD_SECURED"))
                    : bps(secured, p.provisionBps("SUBSTANDARD_SECURED")) + bps(unsecured, p.provisionBps("SUBSTANDARD_UNSECURED"));
            case DOUBTFUL_1, DOUBTFUL_2, DOUBTFUL_3 -> bps(secured, p.provisionBps(a.name() + "_SECURED")) + bps(unsecured, p.provisionBps("DOUBTFUL_UNSECURED"));
            default -> bps(l.outstandingMinor(), p.provisionBps("STANDARD"));
        };
    }

    /** Rounded up: a provision is never short by a paisa. */
    static long bps(long amount, int bps) {
        return Math.ceilDiv(Math.multiplyExact(amount, (long) bps), 10_000L);
    }
}
