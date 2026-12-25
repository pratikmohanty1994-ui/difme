package dev.difme.offermate.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import dev.difme.offermate.agent.Model.Catalog;
import dev.difme.offermate.agent.Model.Coupon;
import dev.difme.offermate.agent.Model.Issuer;
import dev.difme.offermate.agent.Model.Item;
import dev.difme.offermate.agent.Model.Offer;
import dev.difme.offermate.agent.Model.Product;
import dev.difme.offermate.agent.Model.Store;
import dev.difme.offermate.jose.Jose;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * The operator's catalogue of stores, bank offers and products. It starts as the seeded sample (flagged
 * {@code sample}) and an operator replaces it through the operator API; every instance re-reads it within
 * {@link #TTL_MS}. It also reads what a shopper asks for: a catalogue product, a store link with the price the
 * shopper sees, or words matched against the catalogue (another kind of purchase is recognised and declined).
 */
public final class Catalogue {
    static final long TTL_MS = 30_000;
    public static final Set<String> KINDS = Set.of("phone", "laptop", "washer", "headphones", "tv", "shoe", "watch", "tablet", "kurta", "home", "other",
            "grocery", "plane", "train", "bus", "bed", "film", "dining", "cab", "medicine", "bill");
    /** The highest price the agent takes (₹10,00,000), as the exchange's sample merchants do. */
    public static final long MAX_LIST_MINOR = 100_000_000L;

    static final Pattern STORE_ID = Pattern.compile("^[a-z0-9-]{2,24}$");
    private static final Pattern HOST = Pattern.compile("^(?=.{3,63}$)[a-z0-9-]+(\\.[a-z0-9-]+)+$");
    private static final Pattern ID = Pattern.compile("^[A-Za-z0-9-]{1,24}$");
    private static final Pattern CODE = Pattern.compile("^[A-Z0-9-]{2,24}$");
    private static final Pattern BIN = Pattern.compile("^[0-9]{6}$");
    static final Pattern WORDS = Pattern.compile("^[\\p{L}\\p{N} .,&'()/+-]{2,80}$");
    /** Other kinds of purchase, in the order they are checked (the first that matches names it). */
    private static final List<Map.Entry<Pattern, String>> OTHER_PACKS = List.of(
            Map.entry(Pattern.compile("\\b(loans?|emi|credit line)\\b", Pattern.CASE_INSENSITIVE), "Loans"),
            Map.entry(Pattern.compile("\\b(mutual funds?|invest\\w*|sip|stocks?|gold)\\b", Pattern.CASE_INSENSITIVE), "Investments"),
            Map.entry(Pattern.compile("\\b(insurance|policy)\\b", Pattern.CASE_INSENSITIVE), "Insurance"));
    private static final Pattern TRIP = Pattern.compile("\\b(flights?|fly|trains?|bus(es)?|hotels?|movies?|dinner|cabs?|taxi)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern PAY = Pattern.compile("\\b(bills?|recharge|electricity)\\b", Pattern.CASE_INSENSITIVE);

    private final dev.difme.offermate.store.Store store;
    private final LiveOffers live;
    private final LongSupplier clock;
    private volatile Catalog cached;
    private volatile long cachedAt;
    private volatile Merged merged;

    /** The operator's catalogue with the stores' feeds in it, as of one feed and one moment. */
    private record Merged(Catalog base, Object feed, long atMs, Catalog all) {}

    public Catalogue(dev.difme.offermate.store.Store store, LiveOffers live, LongSupplier clock) {
        this.store = store;
        this.live = live;
        this.clock = clock;
        store.putCatalogue(write(sample()), true, clock.getAsLong());
    }

    /**
     * The catalogue that counts now: the operator's, with the prices and codes its stores publish in their own feeds
     * ({@link LiveOffers#over}). The sample stays as it is.
     */
    public Catalog get() {
        Catalog base = operators();
        if (base.sample()) return base;
        long now = clock.getAsLong();
        Object feed = live.stores();
        Merged m = merged;
        if (m == null || m.base() != base || m.feed() != feed || now - m.atMs() >= TTL_MS) merged = m = new Merged(base, feed, now, live.over(base));
        return m.all();
    }

    /** The operator's own catalogue, as they wrote it. */
    public Catalog operators() {
        long now = clock.getAsLong();
        Catalog c = cached;
        if (c != null && now - cachedAt < TTL_MS) return c;
        c = read(store.catalogue().orElseThrow());
        cached = c;
        cachedAt = now;
        return c;
    }

    /** The operator's catalogue replaces the sample; refused (422, with every problem) unless it is consistent. */
    public Catalog replace(String body) {
        Catalog in;
        try {
            in = Jose.JSON.readValue(body, Catalog.class);
        } catch (IOException e) {
            throw new Problem(400, "The catalogue is not a stores/offers/products document.");
        }
        if (in == null) throw new Problem(400, "The catalogue is not a stores/offers/products document.");
        List<String> problems = check(in);
        if (!problems.isEmpty()) throw new Problem(422, "The catalogue has problems.", problems.subList(0, Math.min(20, problems.size())));
        Catalog c = new Catalog(in.stores(), in.offers(), in.products(), in.issuers(), in.coupons(), false);
        store.putCatalogue(write(c), false, clock.getAsLong());
        cached = c;
        cachedAt = clock.getAsLong();
        return c;
    }

    static List<String> check(Catalog c) {
        List<String> p = new ArrayList<>();
        if (c.stores() == null || c.stores().isEmpty() || c.stores().size() > 50) p.add("stores: 1 to 50");
        if (c.offers() == null || c.offers().size() > 500) p.add("offers: at most 500");
        if (c.products() == null || c.products().size() > 2_000) p.add("products: at most 2000");
        if (c.issuers().size() > 500) p.add("issuers: at most 500");
        if (c.coupons().size() > 500) p.add("coupons: at most 500");
        if (!p.isEmpty()) return p;
        Set<String> stores = new HashSet<>(), hosts = new HashSet<>(), offers = new HashSet<>(), products = new HashSet<>();
        for (Store s : c.stores()) {
            if (s == null || s.id() == null || !STORE_ID.matcher(s.id()).matches() || !stores.add(s.id())) { p.add("store id: lowercase letters, digits and -, unique"); continue; }
            if (s.name() == null || !WORDS.matcher(s.name()).matches()) p.add("store " + s.id() + ": a name");
            if (s.hosts() == null || s.hosts().isEmpty() || s.hosts().size() > 10) p.add("store " + s.id() + ": 1 to 10 hosts");
            else for (String h : s.hosts()) if (h == null || !HOST.matcher(h).matches() || !hosts.add(h)) p.add("store " + s.id() + ": host " + h + " is not a unique domain name");
            if (s.ucp() != null && Boolean.TRUE.equals(s.phoneCheckout())) p.add("store " + s.id() + ": phoneCheckout is for stores without ucp");
            if (s.ucp() != null && !ucpEndpoint(s.ucp())) p.add("store " + s.id() + ": ucp is the store's UCP REST endpoint, an http(s) URL without query or fragment");
            if (s.ucp() != null && s.cardForm() != null) p.add("store " + s.id() + ": cardForm is for stores without ucp");
            if (s.cardForm() != null && !cardForm(s.cardForm()))
                p.add("store " + s.id() + ": cardForm has a cart page (http(s), with {product}), up to 10 further hosts, and the selectors total, pay, done, failed and maybe bank, guest, codeField with codeApply");
            Model.Affiliate a = s.affiliate();
            if (a != null && (a.network() == null || !STORE_ID.matcher(a.network()).matches() || a.publisherId() == null || !ID.matcher(a.publisherId()).matches()
                    || !Referrals.linkTemplate(a.link())))
                p.add("store " + s.id() + ": affiliate has a network, a publisherId and a link with {click}: an https deep link with {url}, or ?name=value to add to the page");
            if (a != null && (a.cashback() < 0 || a.cashback() > 100)) p.add("store " + s.id() + ": affiliate cashbackPct 0 to 100");
        }
        for (Offer o : c.offers()) {
            if (o == null || o.id() == null || !ID.matcher(o.id()).matches() || !offers.add(o.id())) { p.add("offer id: letters, digits and -, unique"); continue; }
            if (!stores.contains(o.store())) p.add("offer " + o.id() + ": unknown store");
            if (o.bank() == null || !WORDS.matcher(o.bank()).matches()) p.add("offer " + o.id() + ": a bank name");
            if (o.pct() < 0 || o.pct() > 90) p.add("offer " + o.id() + ": pct 1 to 90, or 0 for a flat amount");
            if (o.source() != null) p.add("offer " + o.id() + ": source is for offers read from the banks");
            if (o.capMinor() < 100 || o.capMinor() > MAX_LIST_MINOR) p.add("offer " + o.id() + ": capMinor ₹1 to ₹10,00,000");
            if (o.minOrderMinor() < 0 || o.minOrderMinor() > MAX_LIST_MINOR) p.add("offer " + o.id() + ": minOrderMinor up to ₹10,00,000");
        }
        for (Product x : c.products()) {
            if (x == null || x.id() == null || !ID.matcher(x.id()).matches() || !products.add(x.id())) { p.add("product id: letters, digits and -, unique"); continue; }
            if (x.name() == null || !WORDS.matcher(x.name()).matches()) p.add("product " + x.id() + ": a name");
            if (x.category() == null || !WORDS.matcher(x.category()).matches()) p.add("product " + x.id() + ": a category");
            if (!stores.contains(x.store())) p.add("product " + x.id() + ": unknown store");
            if (x.listMinor() < 100 || x.listMinor() > MAX_LIST_MINOR) p.add("product " + x.id() + ": listMinor ₹1 to ₹10,00,000");
            if (x.model() != null && !ID.matcher(x.model()).matches()) p.add("product " + x.id() + ": model of letters, digits and -");
            if ((x.rating() == null) != (x.ratings() == null) || x.rating() != null && !(x.rating() >= 1 && x.rating() <= 5) || x.ratings() != null && x.ratings() < 1)
                p.add("product " + x.id() + ": a rating from 1 to 5 with how many people gave it");
            if (x.url() != null && !parseLink(x.url(), c.stores()).map(l -> l[0].equals(x.store())).orElse(false)) p.add("product " + x.id() + ": url is its https page at the store");
            if (x.deliveryMinor() != null && (x.deliveryMinor() < 0 || x.deliveryMinor() > MAX_LIST_MINOR)) p.add("product " + x.id() + ": deliveryMinor ₹0 to ₹10,00,000");
            if (!KINDS.contains(x.kind())) p.add("product " + x.id() + ": kind one of " + new java.util.TreeSet<>(KINDS));
            if (x.bill() != null) for (String bad : Payables.check(x)) p.add("product " + x.id() + ": " + bad);
            if (x.booking() != null) for (String bad : Bookings.check(x)) p.add("product " + x.id() + ": " + bad);
        }
        Set<String> coupons = new HashSet<>();
        for (Coupon k : c.coupons()) {
            if (k == null || k.id() == null || !ID.matcher(k.id()).matches() || !coupons.add(k.id())) { p.add("coupon id: letters, digits and -, unique"); continue; }
            if (!stores.contains(k.store())) p.add("coupon " + k.id() + ": unknown store");
            if (k.code() == null || !CODE.matcher(k.code()).matches()) p.add("coupon " + k.id() + ": code of capital letters, digits and -");
            if (k.pct() != null && (k.pct() < 1 || k.pct() > 90)) p.add("coupon " + k.id() + ": pct 1 to 90, or none for a flat amount");
            if (k.capMinor() < 100 || k.capMinor() > MAX_LIST_MINOR) p.add("coupon " + k.id() + ": capMinor ₹1 to ₹10,00,000");
            if (k.minOrderMinor() < 0 || k.minOrderMinor() > MAX_LIST_MINOR) p.add("coupon " + k.id() + ": minOrderMinor up to ₹10,00,000");
            if (k.category() != null && !WORDS.matcher(k.category()).matches()) p.add("coupon " + k.id() + ": a category");
        }
        Set<String> bins = new HashSet<>();
        for (Issuer i : c.issuers()) {
            if (i == null || i.bin() == null || !BIN.matcher(i.bin()).matches() || !bins.add(i.bin())) { p.add("issuer bin: six digits, unique"); continue; }
            if (i.bank() == null || !WORDS.matcher(i.bank()).matches()) p.add("issuer " + i.bin() + ": a bank name");
        }
        return p;
    }

    static boolean ucpEndpoint(String u) {
        if (u.length() > 200) return false;
        try {
            URI uri = new URI(u);
            return ("https".equals(uri.getScheme()) || "http".equals(uri.getScheme())) && uri.getHost() != null && uri.getRawUserInfo() == null
                    && uri.getRawQuery() == null && uri.getRawFragment() == null;
        } catch (URISyntaxException e) {
            return false;
        }
    }

    /**
     * The card offers that count at a store now: the operator's, and the banks' live ones for banks the operator says
     * nothing about there (the operator knows its stores better than a page does). Live offers never mix with the sample.
     */
    public List<Offer> offers(String store) {
        Catalog c = get();
        long now = clock.getAsLong();
        List<Offer> out = new ArrayList<>(c.offers().stream().filter(o -> o.store().equals(store) && o.runs(now)).toList());
        if (c.sample()) return out;
        Set<String> named = new HashSet<>();
        for (Offer o : c.offers()) if (o.store().equals(store)) named.add(o.bank());
        for (Offer o : live.at(store)) if (!named.contains(o.bank())) out.add(o);
        return out;
    }

    /** Every coupon the operator lists for a store, also those that don't fit this product or a bank offer. */
    public List<Coupon> coupons(String store) {
        return get().coupons().stream().filter(k -> k.store().equals(store)).toList();
    }

    /** The store's coupons that take something off this product together with a bank offer: the agent only buys with one. */
    public List<Coupon> coupons(Item item, String category) {
        return get().coupons().stream().filter(k -> k.store().equals(item.store()) && k.withBankOffer() && Pricing.couponOff(k, item.listMinor(), category) > 0).toList();
    }

    /** The least it could cost, delivered: the best coupon and bank offer together, whoever holds the card. */
    long least(Item item, String category) {
        List<Offer> offers = offers(item.store());
        long least = afterOffer(offers, item.listMinor());
        for (Coupon k : coupons(item, category)) least = Math.min(least, afterOffer(offers, item.listMinor() - Pricing.couponOff(k, item.listMinor(), category)));
        return least + item.delivery();
    }

    private static long afterOffer(List<Offer> offers, long price) {
        Offer o = Pricing.best(offers, price);
        return o == null ? price : price - Pricing.discount(o, price);
    }

    /** The store, if the catalogue has it. */
    public Optional<Store> store(String id) {
        return get().stores().stream().filter(s -> s.id().equals(id)).findFirst();
    }

    /** The bank that issues cards of this BIN, if the operator named it. */
    public Optional<String> bankOf(String bin) {
        return get().issuers().stream().filter(i -> i.bin().equals(bin)).map(Issuer::bank).findFirst();
    }

    // ---- reading an ask --------------------------------------------------------------------------------------------

    public sealed interface Understood permits Found, Other, Unknown {}

    /** A product to buy; {@code productId} is the catalogue's (and its store's) id, null for one from a link. */
    public record Found(Item item, String category, String productId) implements Understood {}

    public record Other(String name) implements Understood {}

    public record Unknown(String note) implements Understood {}

    public Understood product(String id) {
        return product(id, null, null, null, null, null);
    }

    /** A booking comes with its day and people, a recharge or bill with its number; goods come without. */
    public Understood product(String id, String date, Integer people, Integer nights, String account, Long amountMinor) {
        Product p = get().products().stream().filter(x -> x.id().equals(id)).findFirst()
                .orElseThrow(() -> new Problem(404, "That product isn't in the catalogue any more."));
        if (p.bill() == null && (account != null || amountMinor != null)) throw new Problem(422, "Only a recharge or bill has a number.");
        if (p.booking() != null) return new Found(Bookings.on(p, date, people, nights, clock.getAsLong()), p.category(), p.id());
        if (date != null || people != null || nights != null) throw new Problem(422, "Only a booking has a day and people.");
        if (p.bill() != null) return new Found(Payables.to(p, account, amountMinor), p.category(), p.id());
        return found(p);
    }

    private static Item item(Product p) {
        return new Item(p.name(), p.store(), p.kind(), p.listMinor(), null, null, p.deliveryMinor(), null, null);
    }

    private static Found found(Product p) {
        return new Found(item(p), p.category(), p.id());
    }

    /** A page at a store, for a shopper who buys there. */
    public record Page(Store store, String url, String name) {}

    /** The product's page, or the store's front page when the catalogue has none. */
    public Page page(String productId) {
        Product p = get().products().stream().filter(x -> x.id().equals(productId)).findFirst()
                .orElseThrow(() -> new Problem(404, "That product isn't in the catalogue any more."));
        Store s = get().stores().stream().filter(x -> x.id().equals(p.store())).findFirst().orElseThrow();
        return new Page(s, p.url() != null ? p.url() : "https://" + s.hosts().get(0) + "/", p.name());
    }

    private static boolean cardForm(Model.CardForm f) {
        for (String s : new String[] {f.total(), f.pay(), f.done(), f.failed()}) if (s == null || s.isBlank() || s.length() > 200) return false;
        for (String s : new String[] {f.bank(), f.guest(), f.codeField(), f.codeApply()}) if (s != null && (s.isBlank() || s.length() > 200)) return false;
        if ((f.codeField() == null) != (f.codeApply() == null) || f.merchantId() != null && !ID.matcher(f.merchantId()).matches()) return false;
        if (f.hosts() != null && (f.hosts().size() > 10 || !f.hosts().stream().allMatch(h -> h != null && HOST.matcher(h).matches()))) return false;
        if (f.cart() == null || f.cart().length() > 500 || !f.cart().contains("{product}")) return false;
        try {
            java.net.URI u = new java.net.URI(f.cart().replaceAll("\\{(product|coupon|bin|click|date|people|nights|account|amount)}", "x"));
            // the host is the operator's, never the product's: a placeholder may only be in the path or the query
            return ("https".equals(u.getScheme()) || "http".equals(u.getScheme())) && u.getHost() != null && u.getUserInfo() == null && u.getRawFragment() == null
                    && f.cart().startsWith(u.getScheme() + "://" + u.getRawAuthority() + "/");
        } catch (java.net.URISyntaxException e) {
            return false;
        }
    }

    public Page page(String link, String name) {
        List<Store> stores = get().stores();
        String[] l = parseLink(link, stores).orElseThrow(() -> new Problem(422, "That isn't a product link from a store OfferMate supports."));
        String n = name != null ? name : l[2].isEmpty() ? "Product from your link" : l[2];
        return new Page(stores.stream().filter(s -> s.id().equals(l[0])).findFirst().orElseThrow(), l[1], n);
    }

    /** What a shopper sees: {@code earns} says the store may pay OfferMate, without the terms, and {@code cashback} that the shopper gets a share; {@code agentPays}, that it has a card form. */
    public com.fasterxml.jackson.databind.JsonNode shoppers() {
        Catalog all = get();
        com.fasterxml.jackson.databind.node.ObjectNode c = Jose.JSON.valueToTree(all);
        c.set("offers", Jose.JSON.valueToTree(all.stores().stream().flatMap(s -> offers(s.id()).stream()).toList()));
        for (var n : c.path("stores")) {
            var s = (com.fasterxml.jackson.databind.node.ObjectNode) n;
            var affiliate = s.remove("affiliate");
            if (affiliate != null) s.put("earns", true);
            if (affiliate != null && affiliate.path("cashbackPct").asInt() > 0) s.put("cashback", true);
            if (s.remove("cardForm") != null) s.put("agentPays", true);
        }
        return c;
    }

    public Understood link(String link, String title, long listMinor, Long deliveryMinor) {
        Catalog c = get();
        Optional<String[]> l = parseLink(link, c.stores());
        if (l.isEmpty()) throw new Problem(422, "That isn't a product link from a store OfferMate supports.");
        if (listMinor < 100 || listMinor > MAX_LIST_MINOR) throw new Problem(422, "Enter the price the store shows.");
        if (deliveryMinor != null && (deliveryMinor < 0 || deliveryMinor > MAX_LIST_MINOR)) throw new Problem(422, "Enter the delivery charge the store shows.");
        String t = title == null ? "" : title.strip();
        if (t.isEmpty()) t = l.get()[2];
        if (t.isEmpty()) t = "Product from your link";
        if (t.length() > 80) t = t.substring(0, 80);
        return new Found(new Item(t, l.get()[0], "other", listMinor, l.get()[1], null, deliveryMinor, null, null), "Other", null);
    }

    public Understood text(String text) {
        return text(text, null);
    }

    /** {@code only}: the stores the shopper's budget names, looked in first; null for any. */
    public Understood text(String text, List<String> only) {
        String t = text.strip();
        for (var e : OTHER_PACKS) if (e.getKey().matcher(t).find()) return new Other(e.getValue());
        if (PAY.matcher(t).find()) return new Unknown("Open Recharges and bills and enter the number it is for.");
        List<String> words = new ArrayList<>();
        for (String w : t.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")) if (w.length() >= 3) words.add(w);
        Product best = null;
        int bestScore = 0;
        for (Product p : get().products()) {
            if (p.booking() != null || p.bill() != null) continue;           // it needs a day or a number: the app asks for one
            String hay = (p.name() + " " + p.category() + " " + p.kind()).toLowerCase(Locale.ROOT);
            int score = 0;
            for (String w : words) if (hay.contains(w) || w.endsWith("s") && hay.contains(w.substring(0, w.length() - 1))) score++;
            if (score > bestScore) { best = p; bestScore = score; }
        }
        if (best == null && TRIP.matcher(t).find()) return new Unknown("Open the bookings and choose the day and how many people.");
        if (best == null) return new Unknown("I couldn't find that in the catalogue. Paste the product's link from the store, with the price you see.");
        if (best.model() != null) best = cheapest(best.model(), only);
        return found(best);
    }

    /** The listing of a model that costs least, delivered, after its store's best coupon and bank offer. */
    private Product cheapest(String model, List<String> only) {
        List<Product> all = get().products().stream().filter(p -> model.equals(p.model())).toList();
        List<Product> allowed = only == null ? all : all.stream().filter(p -> only.contains(p.store())).toList();
        return (allowed.isEmpty() ? all : allowed).stream().min(java.util.Comparator.comparingLong(p -> least(item(p), p.category()))).orElseThrow();
    }

    /** {store, url without its fragment, a title from the path} for an https link to a catalogue store's host. */
    static Optional<String[]> parseLink(String text, List<Store> stores) {
        String t = text == null ? "" : text.strip();
        if (t.length() > 2_000) return Optional.empty();
        if (t.regionMatches(true, 0, "www.", 0, 4)) t = "https://" + t;
        URI u;
        try {
            u = new URI(t);
        } catch (URISyntaxException e) {
            return Optional.empty();
        }
        if (!"https".equalsIgnoreCase(u.getScheme()) || u.getRawUserInfo() != null || u.getPort() != -1 || u.getHost() == null) return Optional.empty();
        String host = u.getHost().toLowerCase(Locale.ROOT);
        for (Store s : stores) {
            for (String h : s.hosts()) {
                if (host.equals(h) || host.endsWith("." + h)) {
                    int hash = t.indexOf('#');
                    return Optional.of(new String[] {s.id(), hash < 0 ? t : t.substring(0, hash), titleFrom(u.getRawPath())});
                }
            }
        }
        return Optional.empty();
    }

    /** "/Phone-Model-256GB/dp/B0X" → "Phone Model 256GB": the longest wordy path segment. */
    private static String titleFrom(String rawPath) {
        String best = "";
        if (rawPath == null) return best;
        for (String part : rawPath.split("/")) {
            String d;
            try {
                d = URLDecoder.decode(part.replace("+", "%2B"), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                d = part;
            }
            if (d.length() > 3 && d.matches(".*[A-Za-z].*") && !d.matches("(?i)dp|p|s|search|buy|product") && d.length() > best.length()) best = d;
        }
        String title = best.replaceAll("[-_+]+", " ").replaceAll("\\s+", " ").strip();
        title = title.replaceAll("[^\\p{L}\\p{N} .,&'()/-]", "");
        return title.length() > 80 ? title.substring(0, 80) : title;
    }

    private static Catalog sample() {
        try (InputStream in = Catalogue.class.getResourceAsStream("/catalogue/sample.json")) {
            Catalog c = Jose.JSON.readValue(in, Catalog.class);
            if (!check(c).isEmpty()) throw new IllegalStateException("the sample catalogue is inconsistent: " + check(c));
            return c;
        } catch (IOException e) {
            throw new IllegalStateException("the sample catalogue is missing", e);
        }
    }

    private static String write(Catalog c) {
        try {
            return Jose.JSON.writeValueAsString(c);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Catalog read(String s) {
        try {
            return Jose.JSON.readValue(s, Catalog.class);
        } catch (IOException e) {
            throw new IllegalStateException("the stored catalogue is unreadable", e);
        }
    }
}
