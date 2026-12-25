package dev.difme.vc.mandate;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The bounds of a purchase mandate that say what the agent may buy <em>on its own</em> (ADR-030's mandate, ADR-042): where, what,
 * how good, how much of it, from when and how often. A purchase outside one goes back to the human: it is allowed only with
 * their approval of that purchase. What the closed mandate doesn't say counts as outside. The caps stay absolute.
 */
final class PurchaseMatch {
    private static final ZoneOffset INDIA = ZoneOffset.ofHoursMinutes(5, 30);

    private PurchaseMatch() {}

    /** What is wrong with the bounds of a mandate being registered, or null. The schema has checked their form. */
    static String boundsProblem(JsonNode pc, long exp) {
        if (pc.path("min_order_minor").asLong(0) > pc.path("max_order_minor").asLong()) return "min_order_minor above max_order_minor";
        if (pc.path("not_before").asLong(0) >= exp) return "not_before is not before exp";
        return null;
    }

    static List<String> outside(JsonNode pc, JsonNode closed, long now) {
        List<String> out = new ArrayList<>();
        JsonNode a = closed.path("action");
        if (pc.has("not_before") && now < pc.path("not_before").asLong()) out.add("not_started");
        if (pc.has("allowed_merchants") && !holds(pc.path("allowed_merchants"), a.path("merchant"))) out.add("merchant_not_allowed");
        if (pc.has("allowed_goods_categories") && !holds(pc.path("allowed_goods_categories"), a.path("category"))) out.add("category_not_allowed");
        if (pc.has("allowed_goods")) {
            boolean ok = false;
            for (JsonNode g : pc.path("allowed_goods")) ok |= named(a.path("title").asText(), g.asText());
            if (!ok) out.add("goods_not_allowed");
        }
        if (pc.has("max_quantity") && !(a.path("quantity").asLong(Long.MAX_VALUE) <= pc.path("max_quantity").asLong())) out.add("over_quantity");
        if (pc.has("min_rating_tenths") && a.path("rating_tenths").asInt(0) < pc.path("min_rating_tenths").asInt()) out.add("below_rating");
        if (pc.has("min_order_minor") && closed.path("amount_minor").asLong() < pc.path("min_order_minor").asLong()) out.add("under_order_minimum");
        if (pc.has("min_saving_minor") && a.path("saving_minor").asLong(0) < pc.path("min_saving_minor").asLong()) out.add("saves_too_little");
        return out;
    }

    /** The first second of the period that {@code recurrence} counts in: the day, the week from Monday or the month, India time. */
    static long periodStart(String every, long now) {
        OffsetDateTime day = Instant.ofEpochSecond(now).atOffset(INDIA).truncatedTo(ChronoUnit.DAYS);
        return (switch (every) {
            case "DAY" -> day;
            case "WEEK" -> day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            case "MONTH" -> day.withDayOfMonth(1);
            default -> throw new IllegalArgumentException("recurrence.every " + every);
        }).toEpochSecond();
    }

    private static boolean holds(JsonNode list, JsonNode value) {
        for (JsonNode x : list) if (value.isTextual() && x.asText().equals(value.asText())) return true;
        return false;
    }

    /** Every word of the phrase is in the name, a plural as its singular. The same rule as Rules in offermate-svc. */
    static boolean named(String name, String phrase) {
        String in = name.toLowerCase(Locale.ROOT);
        int words = 0;
        for (String w : phrase.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")) {
            if (w.isEmpty()) continue;
            words++;
            if (!in.contains(w.length() > 3 && w.endsWith("s") ? w.substring(0, w.length() - 1) : w)) return false;
        }
        return words > 0;
    }
}
