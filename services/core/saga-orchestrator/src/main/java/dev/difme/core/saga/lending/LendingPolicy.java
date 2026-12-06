package dev.difme.core.saga.lending;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;

/**
 * The lending policy (ADR-025) as data: IRAC thresholds and provisioning rates, co-lending limits, collection actions
 * and the GL accounts provisioning and co-lending post to. Loaded from {@code lending-policy.json} (classpath, or LENDING_POLICY).
 */
public record LendingPolicy(Irac irac, CoLendingRules coLending, CollectionRules collections, Gl gl, Map<String, String> glCodes, WriteOff writeOff,
                            Restructuring restructuring) {
    public LendingPolicy {
        glCodes = glCodes == null ? Map.of() : glCodes;
        writeOff = writeOff == null ? WriteOff.DEFAULT : writeOff;
        restructuring = restructuring == null ? Restructuring.DEFAULT : restructuring;
    }

    public LendingPolicy(Irac irac, CoLendingRules coLending, CollectionRules collections, Gl gl, Map<String, String> glCodes, WriteOff writeOff) {
        this(irac, coLending, collections, gl, glCodes, writeOff, null);
    }

    public LendingPolicy(Irac irac, CoLendingRules coLending, CollectionRules collections, Gl gl, Map<String, String> glCodes) {
        this(irac, coLending, collections, gl, glCodes, null, null);
    }

    public LendingPolicy(Irac irac, CoLendingRules coLending, CollectionRules collections, Gl gl) {
        this(irac, coLending, collections, gl, null, null, null);
    }

    /**
     * RBI's rule for restructured loans (Prudential Framework for Resolution of Stressed Assets, 2019): a loan is an NPA
     * from its restructuring (an NPA keeps its NPA date) and is not upgraded before the specified period of satisfactory
     * performance ends; {@code reason} is a value of Fineract's LoanRescheduleReason code.
     */
    public record Restructuring(int specifiedPeriodMonths, String reason) {
        static final Restructuring DEFAULT = new Restructuring(12, null);
    }

    /**
     * Which asset classes are charged off (written off) in Fineract, and the charge-off reason (a value of Fineract's
     * ChargeOffReasons code). LOSS assets always are; the policy may add DOUBTFUL_3 (a technical write-off).
     */
    public record WriteOff(java.util.List<String> assets, String reason) {
        static final WriteOff DEFAULT = new WriteOff(java.util.List.of("LOSS"), null);

        public WriteOff {
            assets = assets == null || assets.isEmpty() ? java.util.List.of("LOSS") : java.util.List.copyOf(assets);
        }

        public boolean chargesOff(dev.difme.core.saga.lending.Irac.Asset a) { return assets.contains(a.name()); }
    }

    /**
     * The policy with GL ids filled from Fineract's chart of accounts: {@code glCodes} names each account by its GL code
     * (keys provisionExpense, provisionReserve, coLendingClearing, partnerPayable), so the policy does not carry ids
     * that differ per Fineract. An id set in {@code gl} wins; a code Fineract does not have leaves the id 0 (not posted).
     */
    public LendingPolicy resolved(Map<String, Long> idByCode) {
        java.util.function.ToLongBiFunction<String, Long> id = (k, set) -> set != 0 ? set : idByCode.getOrDefault(glCodes.getOrDefault(k, ""), 0L);
        return new LendingPolicy(irac, coLending, collections, new Gl(id.applyAsLong("provisionExpense", gl.provisionExpense()),
                id.applyAsLong("provisionReserve", gl.provisionReserve()), gl.officeId(), id.applyAsLong("coLendingClearing", gl.coLendingClearing()),
                id.applyAsLong("partnerPayable", gl.partnerPayable()), id.applyAsLong("escrowBank", gl.escrowBank()),
                id.applyAsLong("writtenOff", gl.writtenOff()), id.applyAsLong("recoveryIncome", gl.recoveryIncome())), glCodes, writeOff, restructuring);
    }

    public record Irac(int sma0MaxDpd, int sma1MaxDpd, int sma2MaxDpd, int substandardMaxMonths, int doubtful1MaxMonths, int doubtful2MaxMonths,
                       Map<String, Integer> provisionBps, boolean borrowerLevel) {}
    /** {@code partners}: the co-lending arrangement of each partner, keyed by the Fineract fund its loans carry. */
    public record CoLendingRules(int minOriginatorShareBps, Map<String, CoLending.Arrangement> partners, Map<String, PartnerSettlement> settlement) {
        public CoLendingRules(int minOriginatorShareBps, Map<String, CoLending.Arrangement> partners) { this(minOriginatorShareBps, partners, null); }
        public Map<String, CoLending.Arrangement> partners() { return partners == null ? Map.of() : partners; }
        /** Keyed by partner name; a partner without an entry is not paid out (its payable is carried). */
        public Map<String, PartnerSettlement> settlement() { return settlement == null ? Map.of() : settlement; }
    }

    /**
     * How a partner's payable is paid (ADR-025): a transfer through the payment saga from the originator's escrow
     * account to the partner's settlement account, sent on to its bank. Each account is a ledger id or a business key
     * (its id derived as cmd-svc's provisioning does; the portfolio run creates such accounts before paying out).
     */
    public record PartnerSettlement(String escrowAccountId, String partnerAccountId, String targetBank) {
        public java.util.UUID escrowLedgerId() { return dev.difme.core.common.LedgerAccounts.resolve(escrowAccountId); }

        public java.util.UUID partnerLedgerId() { return dev.difme.core.common.LedgerAccounts.resolve(partnerAccountId); }

        /** The accounts named by business key, in order. */
        public java.util.List<String> businessKeys() {
            return java.util.stream.Stream.of(escrowAccountId, partnerAccountId).filter(dev.difme.core.common.LedgerAccounts::isBusinessKey).toList();
        }
    }
    public record CollectionRules(Map<String, String> actions, int ptpGraceDays, long sarfaesiMinOutstandingMinor) {}
    /**
     * GL accounts (0 = not configured, nothing posted). Co-lending: each repayment's partner share is moved from the
     * clearing account (the part of collections that funds the partner's share) to the partner payable, settled from escrow:
     * a completed pay-out moves it from the payable to the escrow bank account (escrowBank).
     */
    public record Gl(long provisionExpense, long provisionReserve, long officeId, long coLendingClearing, long partnerPayable, long escrowBank,
                     long writtenOff, long recoveryIncome) {
        public Gl(long provisionExpense, long provisionReserve, long officeId) { this(provisionExpense, provisionReserve, officeId, 0, 0, 0, 0, 0); }
        public Gl(long provisionExpense, long provisionReserve, long officeId, long coLendingClearing, long partnerPayable) {
            this(provisionExpense, provisionReserve, officeId, coLendingClearing, partnerPayable, 0, 0, 0);
        }
        public Gl(long provisionExpense, long provisionReserve, long officeId, long coLendingClearing, long partnerPayable, long escrowBank) {
            this(provisionExpense, provisionReserve, officeId, coLendingClearing, partnerPayable, escrowBank, 0, 0);
        }
    }

    static final ObjectMapper JSON = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    public static LendingPolicy load() {
        String path = System.getenv("LENDING_POLICY");
        try (InputStream in = path != null ? new java.io.FileInputStream(path) : LendingPolicy.class.getResourceAsStream("/lending-policy.json")) {
            return JSON.readValue(in, LendingPolicy.class).validated();
        } catch (IOException e) {
            throw new IllegalStateException("lending policy: " + e.getMessage(), e);
        }
    }

    public int provisionBps(String key) {
        Integer v = irac.provisionBps().get(key);
        if (v == null) throw new IllegalStateException("lending policy: no provision rate " + key);
        return v;
    }

    LendingPolicy validated() {
        if (!(0 < irac.sma0MaxDpd() && irac.sma0MaxDpd() < irac.sma1MaxDpd() && irac.sma1MaxDpd() < irac.sma2MaxDpd()))
            throw new IllegalStateException("lending policy: SMA bounds must increase");
        if (!(irac.substandardMaxMonths() < irac.doubtful1MaxMonths() && irac.doubtful1MaxMonths() < irac.doubtful2MaxMonths()))
            throw new IllegalStateException("lending policy: NPA age bounds must increase");
        for (String k : new String[] {"STANDARD", "SUBSTANDARD_SECURED", "SUBSTANDARD_UNSECURED", "DOUBTFUL_1_SECURED", "DOUBTFUL_2_SECURED",
                "DOUBTFUL_3_SECURED", "DOUBTFUL_UNSECURED", "LOSS"}) {
            int v = provisionBps(k);
            if (v < 0 || v > 10_000) throw new IllegalStateException("lending policy: rate " + k + " out of range");
        }
        if (restructuring.specifiedPeriodMonths() < 12) throw new IllegalStateException("lending policy: restructuring period under 12 months");
        for (String a : writeOff.assets())
            if (!a.equals("LOSS") && !a.equals("DOUBTFUL_3")) throw new IllegalStateException("lending policy: write-off of " + a + " (LOSS or DOUBTFUL_3 only)");
        if (coLending.minOriginatorShareBps() <= 0 || coLending.minOriginatorShareBps() >= 10_000)
            throw new IllegalStateException("lending policy: co-lending share");
        CoLending cl = new CoLending(this);
        coLending.partners().forEach((fund, a) -> {
            try { cl.validate(a); } catch (IllegalArgumentException e) { throw new IllegalStateException("lending policy: co-lending partner " + fund + ": " + e.getMessage()); }
        });
        coLending.settlement().forEach((partner, st) -> {
            if (st.escrowAccountId() == null || st.escrowAccountId().isBlank() || st.partnerAccountId() == null || st.partnerAccountId().isBlank()
                    || st.escrowLedgerId().equals(st.partnerLedgerId()))
                throw new IllegalStateException("lending policy: settlement of " + partner + " needs two different accounts");
            if (st.targetBank() == null || st.targetBank().isBlank()) throw new IllegalStateException("lending policy: settlement of " + partner + " needs a target bank");
        });
        return this;
    }
}
