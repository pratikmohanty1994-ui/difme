package dev.difme.offermate.agent;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * What else a budget says, beyond its amounts, card, address and end (ADR-030's mandate, ADR-042): where, what, how good, how
 * often and from when. Each is absent when the shopper set no such limit. The shopper signs them in the open mandate, the
 * agent keeps to them, and vc-mandate-svc refuses a purchase outside them unless the shopper approves that one.
 *
 * @param stores          the only stores the agent may buy from (catalogue ids)
 * @param categories      the only kinds of product, as the catalogue names them
 * @param goods           words of which one phrase must be in the product's name ("running shoes")
 * @param minOrderMinor   the least one order costs
 * @param minRatingTenths the least the product is rated by the store's customers, out of 50
 * @param often           at most so many purchases in a day, a week (from Monday) or a month
 * @param startsAtMs      the agent buys nothing on its own before this
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Rules(List<String> stores, List<String> categories, List<String> goods, Long minOrderMinor, Integer minRatingTenths, Often often,
                    Long startsAtMs) {
    static final int MAX_LIST = 20, MAX_WORDS = 60, MAX_OFTEN = 100;

    public record Often(String every, int purchases) {
        String text() {
            return (purchases == 1 ? "once" : purchases + " times") + " a " + every.toLowerCase(Locale.ROOT);
        }
    }

    /** What the agent is about to buy, as far as it is known; a limit on what isn't known counts as not met. */
    record Buying(String store, String category, String name, Integer ratingTenths, long payMinor) {}

    /** The rules as they are kept and signed: checked, empty lists and a start that is already past left out; null for none. */
    static Rules checked(Rules in, long perOrderMinor, long now, long expiresAtMs, Model.Catalog catalog) {
        if (in == null) return null;
        List<String> stores = list(in.stores, Allowances.MAX_STORES, "stores");
        Set<String> known = catalog.stores().stream().map(Model.Store::id).collect(Collectors.toSet());
        if (stores != null && !known.containsAll(stores)) throw new Problem(422, "Choose stores OfferMate knows.");
        List<String> kinds = list(in.categories, MAX_LIST, "kinds of product");
        Set<String> sold = catalog.products().stream().map(Model.Product::category).collect(Collectors.toSet());
        if (kinds != null && !sold.containsAll(kinds)) throw new Problem(422, "Choose kinds of product OfferMate's stores sell.");
        List<String> goods = list(in.goods, 10, "products");
        if (goods != null && goods.stream().anyMatch(g -> words(g).length == 0)) throw new Problem(422, "Name each product in a few words.");
        if (in.minOrderMinor != null && (in.minOrderMinor < 100 || in.minOrderMinor > perOrderMinor))
            throw new Problem(422, "The least for one order is between ₹1 and the most for one order.");
        if (in.minRatingTenths != null && (in.minRatingTenths < 10 || in.minRatingTenths > 50)) throw new Problem(422, "A rating is between 1 and 5.");
        if (in.often != null && (in.often.purchases < 1 || in.often.purchases > MAX_OFTEN || in.often.every == null
                || !List.of("DAY", "WEEK", "MONTH").contains(in.often.every)))
            throw new Problem(422, "How often: 1 to " + MAX_OFTEN + " purchases a day, a week or a month.");
        if (in.startsAtMs != null && in.startsAtMs >= expiresAtMs) throw new Problem(422, "The budget starts before it ends.");
        Rules r = new Rules(stores, kinds, goods, in.minOrderMinor, in.minRatingTenths, in.often, in.startsAtMs == null || in.startsAtMs <= now ? null : in.startsAtMs);
        return r.equals(new Rules(null, null, null, null, null, null, null)) ? null : r;
    }

    private static List<String> list(List<String> in, int most, String what) {
        if (in == null || in.isEmpty()) return null;
        if (in.size() > most || new HashSet<>(in).size() != in.size() || in.stream().anyMatch(s -> s == null || s.isBlank() || s.length() > MAX_WORDS
                || s.codePoints().anyMatch(Character::isISOControl))) throw new Problem(422, "Name up to " + most + " " + what + ", each once.");
        return List.copyOf(in);
    }

    /** The rules in the mandate the shopper signs (difme.mandate.open.v1, policy_constraints). */
    void sign(ObjectNode pc) {
        if (stores != null) stores.forEach(pc.putArray("allowed_merchants")::add);
        if (categories != null) categories.forEach(pc.putArray("allowed_goods_categories")::add);
        if (goods != null) goods.forEach(pc.putArray("allowed_goods")::add);
        if (minOrderMinor != null) pc.put("min_order_minor", minOrderMinor);
        if (minRatingTenths != null) pc.put("min_rating_tenths", minRatingTenths);
        if (often != null) pc.putObject("recurrence").put("every", often.every).put("purchases", often.purchases);
        if (startsAtMs != null) pc.put("not_before", startsAtMs / 1000);
    }

    /** Why the agent may not buy this on its own, for the shopper; null when nothing here stops it. */
    String outside(Buying b, int boughtInPeriod, long now) {
        if (startsAtMs != null && now < startsAtMs) return "your budget hasn't started yet";
        if (stores != null && !stores.contains(b.store)) return "your budget is for other stores";
        if (categories != null && !categories.contains(b.category)) return "your budget is for " + String.join(", ", categories);
        if (goods != null && goods.stream().noneMatch(g -> named(b.name, g))) return "your budget is for " + String.join(", ", goods);
        if (minRatingTenths != null && b.ratingTenths == null) return "we don't know its rating";
        if (minRatingTenths != null && b.ratingTenths < minRatingTenths) return "it is rated below " + minRatingTenths / 10 + "." + minRatingTenths % 10;
        if (minOrderMinor != null && b.payMinor < minOrderMinor) return "it costs less than " + Pricing.rupees(minOrderMinor);
        if (often != null && boughtInPeriod >= often.purchases) return "your budget allows a purchase " + often.text();
        return null;
    }

    /** When the period that {@code often} counts in began, in India time. */
    long periodStart(long now) {
        ZonedDateTime day = Instant.ofEpochMilli(now).atZone(Allowances.INDIA).truncatedTo(ChronoUnit.DAYS);
        return (switch (often.every) {
            case "WEEK" -> day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            case "MONTH" -> day.withDayOfMonth(1);
            default -> day;
        }).toInstant().toEpochMilli();
    }

    /** What the card's approval page says the budget is for. */
    String text() {
        StringBuilder s = new StringBuilder();
        if (categories != null) s.append("; ").append(String.join(", ", categories));
        if (goods != null) s.append("; ").append(String.join(", ", goods));
        if (minRatingTenths != null) s.append("; rated ").append(minRatingTenths / 10).append('.').append(minRatingTenths % 10).append(" or more");
        if (minOrderMinor != null) s.append("; from ").append(Pricing.rupees(minOrderMinor)).append(" an order");
        return s.toString();
    }

    /** Every word of the phrase is in the name, a plural as its singular. The same rule as PurchaseMatch in vc-mandate-svc. */
    static boolean named(String name, String phrase) {
        String in = name == null ? "" : name.toLowerCase(Locale.ROOT);
        String[] words = words(phrase);
        for (String w : words) if (!in.contains(w.length() > 3 && w.endsWith("s") ? w.substring(0, w.length() - 1) : w)) return false;
        return words.length > 0;
    }

    private static String[] words(String phrase) {
        return java.util.Arrays.stream(phrase.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")).filter(w -> !w.isEmpty()).toArray(String[]::new);
    }
}
