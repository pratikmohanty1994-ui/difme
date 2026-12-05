package dev.difme.core.saga.lending;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;

/**
 * The lending policy (ADR-025) as data: IRAC thresholds and provisioning rates, co-lending limits, collection actions
 * and the GL accounts provisioning posts to. Loaded from {@code lending-policy.json} (classpath, or LENDING_POLICY).
 */
public record LendingPolicy(Irac irac, CoLendingRules coLending, CollectionRules collections, Gl gl) {
    public record Irac(int sma0MaxDpd, int sma1MaxDpd, int sma2MaxDpd, int substandardMaxMonths, int doubtful1MaxMonths, int doubtful2MaxMonths,
                       Map<String, Integer> provisionBps, boolean borrowerLevel) {}
    public record CoLendingRules(int minOriginatorShareBps) {}
    public record CollectionRules(Map<String, String> actions, int ptpGraceDays, long sarfaesiMinOutstandingMinor) {}
    public record Gl(long provisionExpense, long provisionReserve, long officeId) {}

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
        if (coLending.minOriginatorShareBps() <= 0 || coLending.minOriginatorShareBps() >= 10_000)
            throw new IllegalStateException("lending policy: co-lending share");
        return this;
    }
}
