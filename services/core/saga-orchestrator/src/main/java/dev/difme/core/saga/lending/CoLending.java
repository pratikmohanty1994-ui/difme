package dev.difme.core.saga.lending;

/**
 * Co-lending (RBI co-lending model, 2020): one loan funded by an originator (an NBFC that sources and services it and
 * keeps at least the policy's minimum share on its own book) and a partner lender (a bank). Each lender earns its own
 * rate on its share; the borrower pays the blended rate. Every disbursement and repayment is split by share, and the
 * originator, which collects, owes the partner its part (settled from the escrow / collection account).
 */
public final class CoLending {
    public record Arrangement(String partner, int originatorShareBps, int originatorRateBps, int partnerRateBps) {}

    /** A loan amount split between the lenders (any rounding paisa stays with the originator). */
    public record Split(long originatorMinor, long partnerMinor) {}

    /** What the originator owes the partner out of one repayment. */
    public record Settlement(long partnerPrincipalMinor, long partnerInterestMinor, long originatorPrincipalMinor, long originatorInterestMinor) {
        public long partnerTotal() { return partnerPrincipalMinor + partnerInterestMinor; }
    }

    private final LendingPolicy p;

    public CoLending(LendingPolicy p) { this.p = p; }

    public Arrangement validate(Arrangement a) {
        if (a.originatorShareBps() < p.coLending().minOriginatorShareBps() || a.originatorShareBps() >= 10_000)
            throw new IllegalArgumentException("originator must keep at least " + p.coLending().minOriginatorShareBps() / 100.0 + "% and share the loan");
        if (a.originatorRateBps() <= 0 || a.partnerRateBps() <= 0) throw new IllegalArgumentException("rates must be positive");
        return a;
    }

    public Split split(Arrangement a, long amountMinor) {
        long partner = Math.floorDiv(Math.multiplyExact(amountMinor, 10_000L - a.originatorShareBps()), 10_000L);
        return new Split(amountMinor - partner, partner);
    }

    /** The borrower's rate: the lenders' rates weighted by share, in basis points (rounded up). */
    public int blendedRateBps(Arrangement a) {
        return (int) Math.ceilDiv((long) a.originatorShareBps() * a.originatorRateBps() + (10_000L - a.originatorShareBps()) * a.partnerRateBps(), 10_000L);
    }

    /**
     * A repayment's principal is split by share; its interest goes to each lender at its own rate on its share (the
     * blended rate's rounding stays with the originator, which services the loan).
     */
    public Settlement allocate(Arrangement a, long principalPaidMinor, long interestPaidMinor) {
        Split pr = split(a, principalPaidMinor);
        int blended = blendedRateBps(a);
        long partnerInterest = Math.floorDiv(Math.multiplyExact(interestPaidMinor, (10_000L - a.originatorShareBps()) * a.partnerRateBps()),
                10_000L * blended);
        return new Settlement(pr.partnerMinor(), partnerInterest, pr.originatorMinor(), interestPaidMinor - partnerInterest);
    }
}
