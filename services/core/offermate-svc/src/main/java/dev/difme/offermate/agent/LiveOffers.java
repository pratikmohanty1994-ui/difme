package dev.difme.offermate.agent;

import com.fasterxml.jackson.databind.JsonNode;
import dev.difme.offermate.agent.Model.Offer;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * The banks' own published offers, from the offer feed (ADR-045: edge/app/scripts/offer-feed.mjs, the app's reader).
 * Only an offer that surely applies is taken: its discount, cap and least order are stated and it has no condition the
 * agent can't check (selected products or categories, one card, new customers, certain days, instalments, later
 * cashback). An offer ends on its own date, and {@link #FRESH_MS} after it was last read, so a feed that stops doesn't
 * leave old promises behind.
 */
public final class LiveOffers {
    static final long FRESH_MS = 3 * 86_400_000L;
    private static final int MAX = 500;
    private static final List<String> CONDITIONS = List.of("needs", "emi", "only", "except", "code");   // a code nobody would enter at the store

    private final LongSupplier clock;
    private volatile List<Offer> offers = List.of();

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
        offers = List.copyOf(out);
        return out.size();
    }

    /** Those of a store that count now. */
    List<Offer> at(String store) {
        long now = clock.getAsLong();
        return offers.stream().filter(o -> o.store().equals(store) && o.runs(now) && now - o.source().seenAtMs() < FRESH_MS).toList();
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
