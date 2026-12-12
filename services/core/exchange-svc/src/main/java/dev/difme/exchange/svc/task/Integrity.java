package dev.difme.exchange.svc.task;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Agent integrity on the task market (ADR-037 §1, ADR-038 §2): the facts only the exchange knows about an award, for
 * Tazama rule D04 ({@code services/fraud-rules/rule-d04}). Anyone may bid, the buyer's own agents included; these facts
 * make such awards visible to fraud review, they never block or change an award (the verifier's receipt still decides
 * payment).
 *
 * <p>Workloads are compared by SPIFFE ID ({@code spiffe://<trust domain>/ns/<namespace>/sa/<account>}): the same trust
 * domain and namespace is the same operator's deployment ("home"). A trust domain other than the market's own is one
 * federated organisation, so two workloads in the same such domain are linked; the market's own domain is shared by
 * every operator it hosts and links nobody.
 * A task's award time is taken as its bid-close time, which the market stores for every task (awards follow it).
 */
public final class Integrity {

    public static final long DAY_MS = 86_400_000L;
    /** Award history the concentration signal looks at. */
    public static final long CONCENTRATION_WINDOW_MS = 30 * DAY_MS;
    /** Award history the velocity signal looks at. */
    public static final long VELOCITY_WINDOW_MS = DAY_MS;
    /** A provider's affirm rate counts once it has this many outcomes; the z-score needs this many such providers. */
    public static final int MIN_OUTCOMES = 5, MIN_PROVIDERS = 5;

    private Integrity() {}

    /** One award: the task, its buyer, the winner, every provider that committed a bid, and the bid-close time. */
    public record Award(String taskId, String buyer, String winner, long feeMinor, String currency, List<String> bidders, long atMs) {}

    /** What the market knows about one task, read under that task's lock. */
    public record Fact(String buyer, String awarded, long closeAtMs, String provider, TaskMarket.State state) {}

    /** The D04 context ({@code DifmeAgentCtx}); field names are the rule's. */
    public record Context(boolean selfAward, boolean linked, int linkedBids, int buyerAwards30d, double winnerShare30d,
                          int providerAwards24h, double affirmZ) {
        public String channel() { return "task-award"; }
    }

    /** Receives each award once, after the market has recorded it. Must not block; failures are the receiver's. */
    @FunctionalInterface
    public interface Port {
        void awarded(Award award, Context context);

        Port NONE = (a, c) -> {};
    }

    /**
     * The context of {@code a} against the market's tasks ({@code facts} includes the awarded task itself);
     * {@code marketDomain} is the market's own trust domain.
     */
    public static Context context(Award a, List<Fact> facts, String marketDomain) {
        String buyerHome = home(a.buyer()), winnerHome = home(a.winner()), buyerDomain = domain(a.buyer());
        boolean self = buyerHome != null && buyerHome.equals(winnerHome);
        boolean linked = !self && buyerDomain != null && !buyerDomain.equals(marketDomain) && buyerDomain.equals(domain(a.winner()));
        int linkedBids = 0;
        for (String b : Set.copyOf(a.bidders())) {
            if (b.equals(a.winner())) continue;
            String h = home(b);
            if (h != null && (h.equals(winnerHome) || h.equals(buyerHome))) linkedBids++;
        }
        int buyerAwards = 0, toWinner = 0, winnerRecent = 0;
        Map<String, int[]> outcomes = new HashMap<>();   // provider -> {affirmed, total}
        for (Fact f : facts) {
            if (f.awarded() != null && f.closeAtMs() <= a.atMs()) {
                long age = a.atMs() - f.closeAtMs();
                if (age < CONCENTRATION_WINDOW_MS && a.buyer().equals(f.buyer())) {
                    buyerAwards++;
                    if (a.winner().equals(f.awarded())) toWinner++;
                }
                if (age < VELOCITY_WINDOW_MS && a.winner().equals(f.awarded())) winnerRecent++;
            }
            if (f.provider() != null && (f.state() == TaskMarket.State.COMPLETED || f.state() == TaskMarket.State.REJECTED)) {
                int[] o = outcomes.computeIfAbsent(f.provider(), k -> new int[2]);
                if (f.state() == TaskMarket.State.COMPLETED) o[0]++;
                o[1]++;
            }
        }
        double share = buyerAwards == 0 ? 0 : (double) toWinner / buyerAwards;
        return new Context(self, linked, linkedBids, buyerAwards, share, winnerRecent, affirmZ(a.winner(), outcomes));
    }

    /** How far the provider's affirm rate stands above the market's, in standard deviations; 0 without enough history. */
    static double affirmZ(String provider, Map<String, int[]> outcomes) {
        int[] own = outcomes.get(provider);
        if (own == null || own[1] < MIN_OUTCOMES) return 0;
        double sum = 0, sumSq = 0;
        int n = 0;
        for (int[] o : outcomes.values()) {
            if (o[1] < MIN_OUTCOMES) continue;
            double r = (double) o[0] / o[1];
            sum += r;
            sumSq += r * r;
            n++;
        }
        if (n < MIN_PROVIDERS) return 0;
        double mean = sum / n, variance = Math.max(0, sumSq / n - mean * mean);
        if (variance < 1e-12) return 0;
        return ((double) own[0] / own[1] - mean) / Math.sqrt(variance);
    }

    /** {@code <trust domain>/ns/<namespace>}, or null when the ID is not a workload SPIFFE ID. */
    static String home(String spiffe) {
        String[] p = parts(spiffe);
        return p == null ? null : p[0] + "/ns/" + p[1];
    }

    static String domain(String spiffe) {
        String[] p = parts(spiffe);
        return p == null ? null : p[0];
    }

    private static String[] parts(String spiffe) {
        if (spiffe == null || !spiffe.startsWith("spiffe://")) return null;
        String[] s = spiffe.substring("spiffe://".length()).split("/", -1);
        return s.length >= 3 && !s[0].isEmpty() && "ns".equals(s[1]) && !s[2].isEmpty() ? new String[] {s[0], s[2]} : null;
    }
}
