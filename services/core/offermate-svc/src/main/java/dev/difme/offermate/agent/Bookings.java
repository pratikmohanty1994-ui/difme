package dev.difme.offermate.agent;

import dev.difme.offermate.agent.Model.Booked;
import dev.difme.offermate.agent.Model.Booking;
import dev.difme.offermate.agent.Model.Item;
import dev.difme.offermate.agent.Model.Product;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Bookings (ADR-047): a flight, train, bus, room, show, table or ride is a catalogue product with a {@code booking};
 * the shopper adds the day and how many. Its whole price is worked out first, so offers, coupons and limits count on
 * what is really paid. The app applies the same rules (edge/app/src/offermate/bookings.ts).
 */
final class Bookings {
    static final Set<String> SORTS = Set.of("flight", "train", "bus", "stay", "movie", "dining", "ride");
    private static final Set<String> TRAVELS = Set.of("flight", "train", "bus");
    static final int MAX_PEOPLE = 9, MAX_NIGHTS = 30, MAX_AHEAD_DAYS = 330;
    /** The day, time, nights and people join the name, which stays within 80 characters. */
    static final int MAX_NAME = 39;
    private static final long MINUTE_MS = 60_000L, HOUR_MS = 60 * MINUTE_MS, DAY_MS = 24 * HOUR_MS;
    /** Nothing is booked in the last minutes before it starts. */
    private static final long LEAD_MS = 30 * MINUTE_MS;
    /** A partner has 50 minutes to buy, and the shopper 7 days to say something was wrong: it must start in between. */
    private static final long PARTNER_LEAD_MS = 3 * HOUR_MS, PARTNER_AHEAD_MS = 6 * DAY_MS;
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final Locale INDIA = Locale.forLanguageTag("en-IN");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE, d MMM", INDIA);
    private static final Pattern TIME = Pattern.compile("^([01][0-9]|2[0-3]):[0-5][0-9]$");
    private static final Pattern DATE = Pattern.compile("^[0-9]{4}-[0-9]{2}-[0-9]{2}$");

    private Bookings() {}

    /** What is wrong with a catalogue entry; empty when it can be booked. */
    static List<String> check(Product p) {
        Booking b = p.booking();
        List<String> bad = new ArrayList<>();
        if (b.sort() == null || !SORTS.contains(b.sort())) {
            bad.add("booking sort one of " + new java.util.TreeSet<>(SORTS));
            return bad;
        }
        boolean travels = TRAVELS.contains(b.sort());
        if (travels ? !words(b.from()) || !words(b.to()) || b.from().equals(b.to()) || b.place() != null : !words(b.place()) || b.from() != null || b.to() != null)
            bad.add(travels ? "a booking that travels has from and to" : "a booking at a place has place");
        if (b.time() == null ? !"stay".equals(b.sort()) : !TIME.matcher(b.time()).matches()) bad.add("booking time HH:mm");
        if (travels ? b.minutes() == null || b.minutes() < 1 || b.minutes() > 5 * 24 * 60 : b.minutes() != null && (b.minutes() < 1 || b.minutes() > 24 * 60)) bad.add("booking minutes, how long it takes");
        if (b.detail() != null && b.detail().length() > 120 || b.refund() != null && b.refund().length() > 120) bad.add("booking detail and refund up to 120 characters");
        if (p.name() != null && p.name().length() > MAX_NAME) bad.add("a booking's name up to " + MAX_NAME + " characters");
        if (p.deliveryMinor() != null) bad.add("a booking has no delivery");
        return bad;
    }

    private static boolean words(String s) {
        return s != null && Catalogue.WORDS.matcher(s).matches();
    }

    /** The product for this day and these people, at its whole price. */
    static Item on(Product p, String date, Integer people, Integer nights, long now) {
        Booking b = p.booking();
        LocalDate day = null;
        try {
            if (date != null && DATE.matcher(date).matches()) day = LocalDate.parse(date);
        } catch (DateTimeException e) {
            // no such day
        }
        if (day == null) throw new Problem(422, "Pick the day first.");
        if (people == null || people < 1 || people > MAX_PEOPLE) throw new Problem(422, "Book for 1 to " + MAX_PEOPLE + " people at a time.");
        boolean stay = "stay".equals(b.sort());
        if (stay && (nights == null || nights < 1 || nights > MAX_NIGHTS)) throw new Problem(422, "Stay 1 to " + MAX_NIGHTS + " nights.");
        if (!stay && nights != null) throw new Problem(422, "Only a stay has nights.");
        Booked on = new Booked(b.sort(), b.from(), b.to(), b.place(), b.time(), b.minutes(), b.detail(), b.refund(), date, people, nights, p.id());
        long at = startsAt(on);
        boolean tonight = stay && day.equals(LocalDate.ofInstant(Instant.ofEpochMilli(now), IST));
        if (at < now + LEAD_MS && !tonight) throw new Problem(422, "That one has already left or started. Pick a later one.");
        if (at > now + MAX_AHEAD_DAYS * DAY_MS) throw new Problem(422, "That day is too far ahead to book.");
        long price = p.listMinor() * ("ride".equals(b.sort()) ? 1 : stay ? (long) nights * ((people + 1) / 2) : people);
        if (price > Catalogue.MAX_LIST_MINOR) throw new Problem(422, "That comes to more than ₹10,00,000. Book for fewer people or nights.");
        String name = p.name() + ", " + DAY.format(day) + (b.time() == null ? "" : ", " + b.time().replace(':', '.'))
                + (stay ? ", " + nights + (nights == 1 ? " night" : " nights") : "") + ", " + people + (people == 1 ? " person" : " people");
        return new Item(name, p.store(), p.kind(), price, null, null, null, on, null);
    }

    /** When it leaves, starts or (a room) can be entered: the site's own time, which is India's. */
    static long startsAt(Booked b) {
        return LocalDate.parse(b.date()).atTime(LocalTime.parse(b.time() == null ? "14:00" : b.time())).atZone(IST).toInstant().toEpochMilli();
    }

    /** Train tickets need the traveller's own railway account: the agent compares, the shopper books. */
    static boolean selfOnly(Booked b) {
        return "train".equals(b.sort());
    }

    /** Why no buying partner can take it; null when one can. */
    static String noPartner(Booked b, long now) {
        if (selfOnly(b)) return "Railway rules don't let anyone buy train tickets for others for a reward.";
        long at = startsAt(b);
        if (at < now + PARTNER_LEAD_MS) return "It starts too soon for someone else to buy it.";
        if (at > now + PARTNER_AHEAD_MS) return "It is more than 6 days away. A partner's booking must take place while your money is still protected.";
        return null;
    }
}
