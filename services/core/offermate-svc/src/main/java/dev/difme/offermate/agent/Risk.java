package dev.difme.offermate.agent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.offermate.agent.Model.Order;
import dev.difme.offermate.jose.Jose;
import dev.difme.offermate.store.Store;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The buyer's fraud features for the exchange's server-side scorer (the exchange's §11.1 FAIL path: it scores raw
 * features and that score replaces any the client claims; the riskScore OfferMate sends is ignored). They come from
 * the shopper's own order history here, never from the app:
 * <ul>
 *   <li>amountZscore: this amount against the shopper's earlier orders (0 with fewer than three);</li>
 *   <li>txnCount1h, distinctCounterparties24h: orders in the last hour, and distinct stores in the last day;</li>
 *   <li>geoJumpKm1h: 0, since OfferMate collects no location;</li>
 *   <li>newDeviceFlag: 1 while the allowance (the device key that signed it) is less than a day old;</li>
 *   <li>edgeScoreMean24h: 900, since the device's attestation (EAT) was affirmed when the allowance was registered
 *       and is checked again on every approval.</li>
 * </ul>
 */
final class Risk {
    static final double AFFIRMED_EDGE_SCORE = 900;
    private static final int HISTORY = 50;
    private static final double MAX_Z = 10;

    private final Context x;

    Risk(Context x) {
        this.x = x;
    }

    ObjectNode features(String sub, Store.AllowanceRow allowance, long amountMinor) {
        long now = x.now();
        List<Long> amounts = new ArrayList<>();
        int lastHour = 0;
        Set<String> stores = new HashSet<>();
        for (String id : x.store().orderIds(sub, HISTORY)) {
            Order o = x.store().order(sub, id).map(r -> x.read(r.doc(), Order.class)).orElse(null);
            if (o == null || o.split == null) continue;
            amounts.add(o.split.bMinor());
            if (now - o.createdAtMs < 3_600_000L) lastHour++;
            if (now - o.createdAtMs < 86_400_000L && o.product != null) stores.add(o.product.store());
        }
        ObjectNode f = Jose.JSON.createObjectNode();
        f.put("amountZscore", z(amounts, amountMinor));
        f.put("txnCount1h", lastHour);
        f.put("distinctCounterparties24h", stores.size());
        f.put("geoJumpKm1h", 0.0);
        f.put("newDeviceFlag", now - allowance.createdAt() < 86_400_000L ? 1.0 : 0.0);
        f.put("edgeScoreMean24h", AFFIRMED_EDGE_SCORE);
        return f;
    }

    static double z(List<Long> history, long amount) {
        if (history.size() < 3) return 0;
        double mean = history.stream().mapToLong(Long::longValue).average().orElse(0);
        double var = history.stream().mapToDouble(a -> (a - mean) * (a - mean)).sum() / (history.size() - 1);
        double sd = Math.sqrt(var);
        if (sd < 1) return amount == Math.round(mean) ? 0 : (amount > mean ? MAX_Z : -MAX_Z);
        return Math.max(-MAX_Z, Math.min(MAX_Z, (amount - mean) / sd));
    }
}
