package dev.difme.exchange.rails;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.difme.exchange.kernel.BidBook;
import dev.difme.exchange.kernel.CommerceSplit;
import dev.difme.exchange.kernel.Reputation;
import dev.difme.exchange.kernel.Risk;
import dev.difme.exchange.kernel.Weights;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.StringJoiner;
import org.junit.jupiter.api.Test;

/**
 * The FR-01 WASI component (services/hub/plugins/fr01-buy, ADR-016/020) must compute exactly what the kernel does.
 * This test writes the expected answers, from the kernel itself, to services/hub/plugins/fr01-buy/vectors.json and
 * fails when the committed file differs; the hub's WASI host tests replay every vector through the pinned component.
 * Regenerate with -Ddifme.vectors.write=true.
 */
class PluginVectorsTest {
    static final Path PLUGIN = Path.of("../../hub/plugins/fr01-buy");

    // FR-01 parameters (verticals/fr01-buy/vertical.yaml), checked against the component's embedded pack.json below
    static final Weights W = new Weights(0.6, 0.25, 0.15);
    static final Map<String, Weights> FLOW = Map.of("A", new Weights(0.5, 0.4, 0.1), "B", new Weights(0.6, 0.3, 0.1), "C", new Weights(0.7, 0.3, 0.0));
    static final long LMAX = 500_000, MIN_COLLATERAL = 50_000, REF = 5_000_000;
    static final double ALPHA = 0.2, GAMMA = 1.8, ALPHA_BASE = 0.1;
    static final int BACKUPS = 2, GF_BPS = 1000;
    static final Failover.SlashingBps BPS = new Failover.SlashingBps(200, 50);

    @Test
    void packMatchesTheseParameters() throws Exception {
        String p = Files.readString(PLUGIN.resolve("pack.json")).replaceAll("\\s", "");
        for (String s : List.of("\"backups\":2", "\"alpha\":0.2", "\"gammaRev\":1.8", "\"minMinor\":50000", "\"guaranteeFundBps\":1000",
                "\"latencyMaxMicros\":500000,", "\"alphaBase\":0.1", "\"referenceMinor\":5000000", "\"iso51Bps\":200", "\"otherDeclineBps\":50",
                "\"A\":{\"latency\":0.1,\"price\":0.5,\"reputation\":0.4}", "\"B\":{\"latency\":0.1,\"price\":0.6,\"reputation\":0.3}",
                "\"C\":{\"latency\":0.0,\"price\":0.7,\"reputation\":0.3}", "\"weights\":{\"latency\":0.15,\"price\":0.6,\"reputation\":0.25}")) {
            assertTrue(p.contains(s), "pack.json lacks " + s);
        }
    }

    @Test
    void vectorsAreTheKernels() throws Exception {
        Random r = new Random(20261205);
        List<String> v = new ArrayList<>();
        String[] flows = {null, "A", "B", "C"};
        for (int t = 0; t < 40; t++) {
            long max = 10_000 + r.nextInt(5_000_000);
            String flow = flows[t % 4];
            int n = 1 + r.nextInt(7);
            BidBook b = new BidBook(n);
            StringJoiner bids = new StringJoiner(",", "[", "]");
            for (int i = 0; i < n; i++) {
                // repeats provoke the tie-breaks: equal scores, then equal asks
                long ask = t % 5 == 0 && i > 0 ? b.ask(0) : max / 2 + r.nextInt((int) max);
                double rep = t % 5 == 0 && i > 0 ? 90.0 : Math.round(r.nextDouble() * 10_000) / 100.0;
                long lat = t % 5 == 0 && i > 0 ? 10_000 : r.nextInt(800_000);
                b.add(100 + i, ask, rep, lat);
                bids.add("{\"node\":" + (100 + i) + ",\"askMinor\":" + ask + ",\"reputation\":" + rep + ",\"latencyMicros\":" + lat + "}");
            }
            int k = b.rank(max, flow == null ? W : FLOW.get(flow), LMAX);
            StringJoiner ranked = new StringJoiner(",", "[", "]");
            StringJoiner backups = new StringJoiner(",", "[", "]");
            for (int i = 0; i < k; i++) {
                int bid = b.atRank(i);
                ranked.add("{\"node\":" + b.node(bid) + ",\"askMinor\":" + b.ask(bid) + ",\"score\":" + b.score(bid) + "}");
                if (i >= 1 && i <= BACKUPS) backups.add(Integer.toString(b.node(bid)));
            }
            String in = "{\"maxAcceptableMinor\":" + max + (flow == null ? "" : ",\"flow\":\"" + flow + "\"") + ",\"bids\":" + bids + "}";
            String out = "{\"ranked\":" + ranked + ",\"winner\":" + (k == 0 ? "null" : Integer.toString(b.node(b.atRank(0)))) + ",\"backups\":" + backups + "}";
            v.add(vector("rank", in, out));
        }
        Risk.Tier[] tiers = Risk.Tier.values();
        for (int t = 0; t < 30; t++) {
            long value = t == 0 ? 0 : r.nextInt(20_000_000);
            Risk.Tier tier = tiers[t % tiers.length];
            long d = Risk.requiredCollateral(value, ALPHA, GAMMA, tier, MIN_COLLATERAL);
            v.add(vector("collateral", "{\"valueMinor\":" + value + ",\"tier\":\"" + tier + "\"}", "{\"collateralMinor\":" + d + "}"));
        }
        String[] codes = {"00", "05", "51", "54", "61", "91", "96", "14"};
        for (int t = 0; t < 32; t++) {
            String code = codes[t % codes.length];
            boolean backup = t % 3 != 0;
            long value = r.nextInt(10_000_000), locked = t % 4 == 0 ? r.nextInt(5_000) : r.nextInt(2_000_000);
            List<Failover.Candidate> ranked = backup
                    ? List.of(new Failover.Candidate(1, locked), new Failover.Candidate(2, 1)) : List.of(new Failover.Candidate(1, locked));
            Failover.Result res = Failover.run(ranked, value, BPS, id -> id == 1 ? code : Iso8583.APPROVED);
            v.add(vector("slash", "{\"lockedMinor\":" + locked + ",\"valueMinor\":" + value + ",\"responseCode\":\"" + code
                    + "\",\"backupTakesOver\":" + backup + "}", "{\"slashMinor\":" + res.attempts().get(0).slashMinor() + "}"));
        }
        for (int t = 0; t < 30; t++) {
            double prev = Math.round(r.nextDouble() * 10_000) / 100.0, task = t % 6 == 0 ? prev : r.nextInt(101);
            long value = t % 7 == 0 ? 0 : r.nextInt(t % 2 == 0 ? 500_000_000 : 5_000_000);
            double rep = Reputation.update(prev, task, value, REF, ALPHA_BASE);
            v.add(vector("reputation", "{\"previous\":" + prev + ",\"taskScore\":" + task + ",\"valueMinor\":" + value + "}", "{\"reputation\":" + rep + "}"));
        }
        for (int t = 0; t < 30; t++) {
            long list = 1 + r.nextInt(10_000_000);
            int bps = r.nextInt(3_000);
            long y = r.nextInt((int) Math.max(1, list / 50)), f = r.nextInt((int) Math.max(1, list / 50));
            String in = "{\"listMinor\":" + list + ",\"discountBps\":" + bps + ",\"yieldMinor\":" + y + ",\"feeMinor\":" + f + "}";
            try {
                CommerceSplit s = CommerceSplit.of(list, bps, y, f, GF_BPS);
                v.add(vector("split", in, String.format(Locale.ROOT, "{\"list\":%d,\"discount\":%d,\"a\":%d,\"yield\":%d,\"fee\":%d,\"b\":%d,"
                        + "\"buyerSaves\":%d,\"payout\":%d,\"guaranteeFund\":%d}", s.list(), s.discount(), s.a(), s.yield(), s.fee(), s.b(),
                        s.buyerSaves(), s.payout(), s.guaranteeFund())));
            } catch (IllegalArgumentException e) {
                v.add("{\"op\":\"split\",\"input\":" + in + ",\"error\":true}");
            }
        }
        String json = "[\n" + String.join(",\n", v) + "\n]\n";
        Path file = PLUGIN.resolve("vectors.json");
        if (Boolean.getBoolean("difme.vectors.write")) Files.writeString(file, json);
        assertEquals(json, Files.readString(file), "vectors.json is stale: rerun with -Ddifme.vectors.write=true");
    }

    private static String vector(String op, String in, String out) {
        return "{\"op\":\"" + op + "\",\"input\":" + in + ",\"output\":" + out + "}";
    }
}
