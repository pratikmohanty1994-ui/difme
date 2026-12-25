package dev.difme.offermate.agent;

import dev.difme.offermate.agent.Model.Affiliate;
import dev.difme.offermate.store.Store;
import dev.difme.offermate.store.Store.Conversion;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Purchases OfferMate sends to a store that pays for them (ADR-046). Each visit gets a random click id, which says
 * nothing about the shopper. It travels in the store's tracked link when the shopper buys there, or in the UCP
 * checkout's {@code attribution} when the agent buys (only where the operator's agreement with the store allows it).
 * The store's affiliate network reports orders for that id. A report only changes what is recorded here, the shopper's
 * share of a confirmed commission among it ({@link Store#reportConversion}): no money moves on it, and the operator
 * settles against the network's own statement.
 */
public final class Referrals {
    public static final int MAX_AMOUNT_RUPEES = 10_000_000;
    private static final Pattern ORDER = Pattern.compile("^[A-Za-z0-9._:/-]{1,64}$");
    private static final Pattern CLICK = Pattern.compile("^[0-9a-f]{32}$");
    private static final Pattern AMOUNT = Pattern.compile("^[0-9]{1,8}(\\.[0-9]{1,4})?$");
    private static final int MAX_LINES = 5_000;

    public record OpenIn(String productId, String url) {}

    /** The page to open; {@code tracked}: the store may pay OfferMate for what is bought there. */
    public record Opened(String url, boolean tracked) {}

    private final Store store;
    private final Catalogue catalogue;
    private final Networks networks;
    private final LongSupplier clock;

    public Referrals(Store store, Catalogue catalogue, Networks networks, LongSupplier clock) {
        this.store = store;
        this.catalogue = catalogue;
        this.networks = networks;
        this.clock = clock;
    }

    /** The shopper buys at the store by themselves: the product's page there, tracked when the store pays for it. */
    public Opened open(String sub, OpenIn in) {
        if ((in.productId() == null) == (in.url() == null)) throw new Problem(400, "Give a productId or a url.");
        Catalogue.Page page = in.productId() != null ? catalogue.page(in.productId()) : catalogue.page(in.url(), null);
        Affiliate a = page.store().affiliate();
        if (a == null) return new Opened(page.url(), false);
        String click = newClick();
        store.addReferral(click, sub, page.store().id(), a.network(), page.name(), null, a.cashback(), clock.getAsLong());
        return new Opened(trackedLink(a.link(), page.url(), click), true);
    }

    /** What the agent's own checkout for this order tells the store, or null when the agreement doesn't cover it. */
    public Map<String, String> attribution(String customer, String orderId, Model.Item item) {
        Affiliate a = catalogue.store(item.store()).map(Model.Store::affiliate).orElse(null);
        if (a == null || !a.agentOrders()) return null;
        String click = store.addReferral(newClick(), customer, item.store(), a.network(), item.name(), orderId, a.cashback(), clock.getAsLong());
        return Map.of("source", "offermate", "medium", "affiliate", "affiliate_network", a.network(), "publisher_id", a.publisherId(), "click_id", click);
    }

    /**
     * The tracked page a buying partner opens (or their agent is given) for this order, or null when the agreement doesn't
     * cover purchases a partner makes. The partner learns nothing new: the click id names the order to nobody but us.
     */
    public String partnerLink(String customer, String orderId, Model.Item item, String productId) {
        Affiliate a = catalogue.store(item.store()).map(Model.Store::affiliate).orElse(null);
        if (a == null || !Boolean.TRUE.equals(a.exchangeOrders())) return null;
        String page = productId != null ? catalogue.page(productId).url() : item.url();
        if (page == null) return null;
        String click = store.addReferral(newClick(), customer, item.store(), a.network(), item.name(), orderId, a.cashback(), clock.getAsLong());
        return trackedLink(a.link(), page, click);
    }

    /** The shopper's share of the commissions their purchases brought, from the ledger. */
    public Store.Cashback cashback(String sub) {
        return store.cashback(sub, 50);
    }

    /** The shopper's visits to stores, with what the stores reported. */
    public List<Store.Referral> list(String sub) {
        return store.referrals(sub, 50);
    }

    public List<Store.ReferralTotal> totals() {
        return store.referralTotals();
    }

    /** A network's own postback about one order. Repeating it changes nothing; a rejected order stays rejected. */
    public String postback(String network, String query, String bearer) {
        return record(network, networks.postback(network, query, bearer))
                .orElseThrow(() -> new Problem(404, "No visit with that click id came from here to this network."));
    }

    public record Line(int line, String order, String problem) {}

    /** {@code recorded}: orders now as the statement says; {@code notOurs}: clicks that weren't sent from here. */
    public record Reconciled(int recorded, int notOurs, List<Line> problems) {}

    /**
     * The operator loads a network's statement: it records what no postback told us (or for a network that sends none), and
     * points out what doesn't agree. The rules are those of a postback, so loading a file twice changes nothing.
     */
    public Reconciled statement(String network, String csv) {
        List<Networks.Report> lines = networks.statement(network, csv);
        if (lines.size() > MAX_LINES) throw new Problem(422, "At most " + MAX_LINES + " lines at a time.");
        int recorded = 0, notOurs = 0;
        List<Line> problems = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            Networks.Report r = lines.get(i);
            try {
                Optional<String> now = record(network, r);
                if (now.isEmpty()) notOurs++;
                else if (now.get().equals(r.state())) recorded++;
                else problems.add(new Line(i + 1, r.order(), "The statement says " + r.state() + ", but this order is already " + now.get() + "."));
            } catch (Problem e) {
                problems.add(new Line(i + 1, null, e.getMessage()));
            }
        }
        return new Reconciled(recorded, notOurs, problems);
    }

    private Optional<String> record(String network, Networks.Report r) {
        if (r.click() == null || !CLICK.matcher(r.click()).matches() || r.order() == null || !ORDER.matcher(r.order()).matches() || r.state() == null)
            throw new Problem(422, "click, order and status (pending, approved or rejected) are required.");
        long saleMinor = minor(r.sale()), commissionMinor = minor(r.commission());
        if (commissionMinor > saleMinor) throw new Problem(422, "The commission is more than the sale.");
        return store.reportConversion(new Conversion(network, r.order(), r.click(), r.state(), saleMinor, commissionMinor), clock.getAsLong());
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
