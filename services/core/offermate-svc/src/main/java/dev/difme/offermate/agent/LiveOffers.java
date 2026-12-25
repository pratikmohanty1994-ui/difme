package dev.difme.offermate.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.offermate.agent.Model.Catalog;
import dev.difme.offermate.agent.Model.Coupon;
import dev.difme.offermate.agent.Model.Offer;
import dev.difme.offermate.agent.Model.Product;
import dev.difme.offermate.agent.Model.Store;
import dev.difme.offermate.jose.Jose;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * What banks and stores publish themselves, from the offer feed (ADR-045: edge/app/scripts/offer-feed.mjs): the banks'
 * offers, and the prices and codes of the stores that give partners a product feed.
 * Only an offer that surely applies is taken: its discount, cap and least order are stated and it has no condition the
 * agent can't check (selected products or categories, one card, new customers, certain days, instalments, later
 * cashback). An offer ends on its own date, and {@link #FRESH_MS} after it was last read, so a feed that stops doesn't
 * leave old promises behind. A store's prices count for {@link #PRICES_MS} only; then the operator's own count again.
 */
public final class LiveOffers {
    static final long FRESH_MS = 3 * 86_400_000L;
    static final long PRICES_MS = 86_400_000L;
    private static final int MAX = 500, MAX_PRODUCTS = 200, MAX_COUPONS = 50;
    private static final List<String> CONDITIONS = List.of("needs", "emi", "only", "except", "code");   // a code nobody would enter at the store

    private final LongSupplier clock;
    private volatile List<Offer> offers = List.of();
    private volatile Map<String, Shelf> stores = Map.of();

    /** What a store published, and when it was read. */
    private record Shelf(long seenAtMs, JsonNode products, JsonNode coupons) {}

    public LiveOffers(LongSupplier clock) {
        this.clock = clock;
    }

    /** Replaces what is known with a feed; one that isn't a feed changes nothing. Returns how many offers count. */
    public int accept(JsonNode feed) {
        JsonNode in = feed == null ? null : feed.path("offers");
        if (in == null || !in.isArray()) throw new IllegalArgumentException("not an offer feed");
        List<Offer> out = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (JsonNode o : in) {
            Offer read = read(o);
            if (read != null && out.size() < MAX && ids.add(read.id())) out.add(read);
        }
        Map<String, Shelf> shelves = new java.util.HashMap<>();
        for (JsonNode s : feed.path("stores"))
            if (s.path("store").isTextual() && s.path("seenAtMs").isIntegralNumber())
                shelves.put(s.path("store").asText(), new Shelf(Math.min(s.path("seenAtMs").asLong(), clock.getAsLong()), s.path("products"), s.path("coupons")));
        offers = List.copyOf(out);
        stores = Map.copyOf(shelves);
        return out.size();
    }

    /** Those of a store that count now. */
    List<Offer> at(String store) {
        long now = clock.getAsLong();
        return offers.stream().filter(o -> o.store().equals(store) && o.runs(now) && now - o.source().seenAtMs() < FRESH_MS).toList();
    }

    /** Changes whenever a feed was read: what {@link #over} answers may differ then. */
    Object stores() {
        return stores;
    }

    /**
     * The operator's catalogue with the products and codes its stores published lately. A store's own list replaces the
     * operator's for that store: what isn't in it isn't sold there now. Only the operator says which stores there are, and
     * every line is held to the operator's own rules ({@link Catalogue#check}); one that breaks them is left out.
     */
    Catalog over(Catalog base) {
        long now = clock.getAsLong();
        List<Product> products = new ArrayList<>(base.products());
        List<Coupon> coupons = new ArrayList<>(base.coupons());
        for (Store s : base.stores()) {
            Shelf shelf = stores.get(s.id());
            if (shelf == null || now - shelf.seenAtMs() >= PRICES_MS) continue;
            Set<String> others = new HashSet<>();
            for (Product p : products) if (!p.store().equals(s.id())) others.add(p.id());
            List<Product> sold = new ArrayList<>();
            for (JsonNode n : shelf.products()) {
                Product p = as(n, s, Product.class);
                if (p != null && sold.size() < MAX_PRODUCTS && Catalogue.check(only(s, List.of(p), List.of())).isEmpty() && others.add(p.id())) sold.add(p);
            }
            if (sold.isEmpty()) continue;                       // a feed with nothing readable says nothing
            products.removeIf(p -> p.store().equals(s.id()));
            products.addAll(sold);
            coupons.removeIf(k -> k.store().equals(s.id()));
            Set<String> codes = new HashSet<>();
            for (JsonNode n : shelf.coupons()) {
                if (!n.path("untilMs").isIntegralNumber() || n.path("untilMs").asLong() < now || codes.size() >= MAX_COUPONS) continue;
                Coupon k = as(((ObjectNode) n.deepCopy()).without("untilMs"), s, Coupon.class);
                if (k == null) continue;
                k = new Coupon("live-" + digest(s.id() + "|" + k.code()), s.id(), k.code(), k.pct(), k.capMinor(), k.minOrderMinor(), k.category(), k.withBankOffer());
                if (Catalogue.check(only(s, List.of(), List.of(k))).isEmpty() && codes.add(k.code())) coupons.add(k);
            }
        }
        return new Catalog(base.stores(), base.offers(), products, base.issuers(), coupons, false);
    }

    private static Catalog only(Store s, List<Product> products, List<Coupon> coupons) {
        return new Catalog(List.of(s), List.of(), products, List.of(), coupons, false);
    }

    /** A published line as the catalogue's, always of the store whose feed it is in; null when it isn't one. */
    private static <T> T as(JsonNode line, Store s, Class<T> type) {
        if (!(line instanceof ObjectNode o)) return null;
        try {
            return Jose.JSON.treeToValue(o.deepCopy().put("store", s.id()), type);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private Offer read(JsonNode o) {
        for (String c : CONDITIONS) if (o.has(c) && !(o.path(c).isBoolean() && !o.path(c).asBoolean())) return null;
        JsonNode pct = o.path("pct"), cap = o.path("capMinor"), min = o.path("minOrderMinor"), seen = o.path("source").path("seenAtMs"), until = o.path("untilMs");
        String store = o.path("store").asText(), bank = o.path("bank").asText(), url = o.path("source").path("url").asText();
        if (!pct.isIntegralNumber() || !cap.isIntegralNumber() || !min.isIntegralNumber() || !seen.isIntegralNumber() || !(until.isMissingNode() || until.isIntegralNumber())
                || !Catalogue.STORE_ID.matcher(store).matches() || !Catalogue.WORDS.matcher(bank).matches() || !https(url)) return null;
        if (pct.asLong() < 0 || pct.asLong() > 90 || cap.asLong() < 100 || cap.asLong() > Catalogue.MAX_LIST_MINOR || min.asLong() < 0 || min.asLong() > Catalogue.MAX_LIST_MINOR) return null;
        // the feed numbers its offers anew each time; the same terms must stay the same offer while a shopper decides
        String id = "live-" + digest(store + "|" + bank + "|" + pct.asInt() + "|" + cap.asLong() + "|" + min.asLong());
        return new Offer(id, store, bank, pct.asInt(), cap.asLong(), min.asLong(), until.isMissingNode() ? null : until.asLong(),
                new Model.Source(url, Math.min(seen.asLong(), clock.getAsLong())));
    }

    private static boolean https(String url) {
        try {
            URI u = URI.create(url);
            return "https".equals(u.getScheme()) && u.getHost() != null && url.length() <= 500;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String digest(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)), 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
