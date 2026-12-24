package dev.difme.offermate.agent;

import dev.difme.offermate.agent.Model.Affiliate;
import dev.difme.offermate.store.Store;
import dev.difme.offermate.store.Store.Conversion;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Purchases OfferMate sends to a store that pays for them (ADR-046). Each visit gets a random click id, which says
 * nothing about the shopper. It travels in the store's tracked link when the shopper buys there, or in the UCP
 * checkout's {@code attribution} when the agent buys (only where the operator's agreement with the store allows it).
 * The store's affiliate network reports orders for that id. A report only changes what is recorded here: no money moves
 * on it, and the operator settles against the network's own statement.
 */
public final class Referrals {
    public static final int MAX_AMOUNT_RUPEES = 10_000_000;
    private static final Pattern ORDER = Pattern.compile("^[A-Za-z0-9._:/-]{1,64}$");
    private static final Pattern CLICK = Pattern.compile("^[0-9a-f]{32}$");
    private static final Pattern AMOUNT = Pattern.compile("^[0-9]{1,8}(\\.[0-9]{1,4})?$");
    private static final Map<String, String> STATES = Map.of("pending", "PENDING", "tracked", "PENDING", "approved", "CONFIRMED", "confirmed", "CONFIRMED",
            "rejected", "REJECTED", "cancelled", "REJECTED", "canceled", "REJECTED");
    private static final int MIN_KEY = 24;

    public record OpenIn(String productId, String url) {}

    /** The page to open; {@code tracked}: the store may pay OfferMate for what is bought there. */
    public record Opened(String url, boolean tracked) {}

    private final Store store;
    private final Catalogue catalogue;
    private final Map<String, byte[]> keys;
    private final LongSupplier clock;

    /** {@code keys}: "network=key,…", each network's own postback key (at least 24 characters). */
    public Referrals(Store store, Catalogue catalogue, String keys, LongSupplier clock) {
        this.store = store;
        this.catalogue = catalogue;
        this.keys = keys(keys);
        this.clock = clock;
    }

    static Map<String, byte[]> keys(String s) {
        Map<String, byte[]> out = new HashMap<>();
        for (String part : s.split(",")) {
            if (part.isBlank()) continue;
            int eq = part.indexOf('=');
            String key = eq < 0 ? "" : part.substring(eq + 1).strip();
            if (eq < 1 || key.length() < MIN_KEY) throw new IllegalArgumentException("difme.offermate.postback-keys: network=key, a key of at least " + MIN_KEY + " characters");
            out.put(part.substring(0, eq).strip(), key.getBytes(StandardCharsets.UTF_8));
        }
        return Map.copyOf(out);
    }

    /** The shopper buys at the store by themselves: the product's page there, tracked when the store pays for it. */
    public Opened open(String sub, OpenIn in) {
        if ((in.productId() == null) == (in.url() == null)) throw new Problem(400, "Give a productId or a url.");
        Catalogue.Page page = in.productId() != null ? catalogue.page(in.productId()) : catalogue.page(in.url(), null);
        Affiliate a = page.store().affiliate();
        if (a == null) return new Opened(page.url(), false);
        String click = newClick();
        store.addReferral(click, sub, page.store().id(), a.network(), page.name(), null, clock.getAsLong());
        return new Opened(trackedLink(a.link(), page.url(), click), true);
    }

    /** What the agent's own checkout for this order tells the store, or null when the agreement doesn't cover it. */
    public Map<String, String> attribution(String customer, String orderId, Model.Item item) {
        Affiliate a = catalogue.get().stores().stream().filter(s -> s.id().equals(item.store())).findFirst().map(Model.Store::affiliate).orElse(null);
        if (a == null || !a.agentOrders()) return null;
        String click = store.addReferral(newClick(), customer, item.store(), a.network(), item.name(), orderId, clock.getAsLong());
        return Map.of("source", "offermate", "medium", "affiliate", "affiliate_network", a.network(), "publisher_id", a.publisherId(), "click_id", click);
    }

    /** The shopper's visits to stores, with what the stores reported. */
    public List<Store.Referral> list(String sub) {
        return store.referrals(sub, 50);
    }

    public List<Store.ReferralTotal> totals() {
        return store.referralTotals();
    }

    /** A network's report about one order. Repeating it changes nothing; a rejected order stays rejected. */
    public String report(String network, String key, String click, String order, String status, String sale, String commission) {
        byte[] want = keys.get(network);
        if (want == null || key == null || !MessageDigest.isEqual(want, key.getBytes(StandardCharsets.UTF_8))) throw new Problem(401, "Unknown network or key.");
        String state = status == null ? null : STATES.get(status.toLowerCase(Locale.ROOT));
        if (click == null || !CLICK.matcher(click).matches() || order == null || !ORDER.matcher(order).matches() || state == null)
            throw new Problem(422, "click, order and status (pending, approved or rejected) are required.");
        long saleMinor = minor(sale), commissionMinor = minor(commission);
        if (commissionMinor > saleMinor) throw new Problem(422, "The commission is more than the sale.");
        Optional<String> now = store.reportConversion(new Conversion(network, order, click, state, saleMinor, commissionMinor), clock.getAsLong());
        return now.orElseThrow(() -> new Problem(404, "No visit with that click id came from here to this network."));
    }

    private static long minor(String rupees) {
        if (rupees == null || !AMOUNT.matcher(rupees).matches()) throw new Problem(422, "sale and commission are rupee amounts like 1499.50.");
        BigDecimal r = new BigDecimal(rupees);
        if (r.compareTo(BigDecimal.valueOf(MAX_AMOUNT_RUPEES)) > 0) throw new Problem(422, "The amount is too large.");
        return r.movePointRight(2).setScale(0, RoundingMode.HALF_UP).longValueExact();
    }

    private static String newClick() {
        return Ids.hex(16);
    }

    /**
     * {@code link} is the network's deep link with {@code {url}} and {@code {click}}, or, for a store's own programme,
     * {@code ?name=value&…} with {@code {click}}, added to the product's page.
     */
    static String trackedLink(String link, String url, String click) {
        String l = link.replace("{click}", click);
        if (l.startsWith("?")) return url + (url.indexOf('?') < 0 ? "?" : "&") + l.substring(1);
        return l.replace("{url}", URLEncoder.encode(url, StandardCharsets.UTF_8));
    }

    static boolean linkTemplate(String link) {
        if (link == null || link.length() > 300 || !link.contains("{click}")) return false;
        String filled = link.replace("{click}", "c").replace("{url}", "u");
        if (link.startsWith("?")) return !link.contains("{url}") && filled.matches("\\?[A-Za-z0-9._~%&=:/-]+");
        try {
            java.net.URI u = new java.net.URI(filled);
            return link.contains("{url}") && "https".equals(u.getScheme()) && u.getHost() != null && u.getRawUserInfo() == null
                    && !link.substring(0, link.indexOf('{')).equals("https://") && u.getRawQuery() != null && u.getRawFragment() == null;
        } catch (java.net.URISyntaxException e) {
            return false;
        }
    }
}
