package dev.difme.exchange.svc;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import dev.difme.exchange.rails.PaymentHub;
import dev.difme.exchange.rails.hub.HubMirror;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * The payment aggregator that keeps the escrow's money (ADR-042): partners' deposits and buyers' money are collected into
 * its escrow and paid out or refunded from there, as the exchange's own escrow ledger decided. Its settlement report is
 * compared with that ledger's journal, line by line; what does not agree stays a mismatch until a later report puts it
 * right. Today the aggregator is a simulator (services/scheme-sim pa-sim) and must say so in every answer.
 */
final class AggregatorEscrow implements HubMirror.Books {
    /** One movement of the exchange's ledger. day: the settlement day the aggregator gave it (UTC), once it is booked. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Line(String id, String hold, String from, String to, long amountMinor, String note, String state, String day) {
        HubMirror.Move move() { return new HubMirror.Move(id, hold, from, to, amountMinor, note); }
    }

    /** A movement (or a day's balance, "balance-<day>") on which the two books differ; open until they agree. */
    record Mismatch(String id, String day, String reason, boolean open) {}

    private record Entry(String kind, String collection, String party, long amountMinor) {}

    /** What is written down: each line and each mismatch, as they change. */
    interface Journal {
        void line(Line l);

        void mismatch(Mismatch m);
    }

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final String url;
    private final Clock clock;
    private final Journal journal;
    private final Consumer<String> log;
    private final Map<String, Line> lines = new ConcurrentHashMap<>();
    private final Map<String, String> days = new ConcurrentHashMap<>();
    private final Map<String, Mismatch> open = new ConcurrentHashMap<>();
    private volatile long comparedAtMs;

    AggregatorEscrow(String url, Clock clock, Journal journal, Consumer<String> log) {
        this.url = url.replaceAll("/+$", "");
        this.clock = clock;
        this.journal = journal;
        this.log = log;
        this.comparedAtMs = clock.millis();
    }

    /** What was written down before a restart; lines of settled days with nothing open are left out again. */
    void restore(Collection<Line> old, Collection<Mismatch> mismatches) {
        for (Mismatch m : mismatches) if (m.open()) open.put(m.id(), m);
        for (Line l : old) lines.put(l.id(), l);
        forgetSettledDays();
    }

    List<HubMirror.Move> unsent() { return lines.values().stream().filter(l -> "PENDING".equals(l.state())).map(Line::move).toList(); }

    List<String> refused() { return lines.values().stream().filter(l -> "REFUSED".equals(l.state())).map(Line::id).toList(); }

    boolean knows(String id) { return lines.containsKey(id); }

    /** Whether the aggregator could not collect this hold: there is no money behind it. */
    boolean uncollected(String holdId) {
        Line l = lines.get("hold-" + holdId);
        return l != null && "REFUSED".equals(l.state());
    }

    // ---- movements -----------------------------------------------------------------------------------------------------

    @Override
    public PaymentHub.Outcome book(HubMirror.Move m) {
        Entry e = entry(m);
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("id", m.id());
        b.put("collection", e.collection());
        b.put("party", e.party());
        b.put("amount_minor", m.amountMinor());
        HttpResponse<String> r = send(HttpRequest.newBuilder(URI.create(url + "/v1/" + e.kind().toLowerCase(java.util.Locale.ROOT) + "s"))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(StateStore.JSON.valueToTree(b).toString())));
        JsonNode a = answer(r);
        if (r.statusCode() / 100 == 2) {
            days.put(m.id(), LocalDate.parse(a.path("settled_on").asText()).toString());
            return new PaymentHub.Outcome("DONE", a.path("settled_on").asText());
        }
        if (r.statusCode() / 100 == 4) return new PaymentHub.Outcome("REJECTED", a.path("error").asText());
        throw new IllegalStateException("aggregator HTTP " + r.statusCode() + ": " + a.path("error").asText());
    }

    /** {@link HubMirror.Journal}: called PENDING before a movement is sent, then BOOKED or REFUSED. */
    void record(HubMirror.Move m, String state) {
        String day = "PENDING".equals(state) ? null : "BOOKED".equals(state) ? days.remove(m.id()) : today().toString();
        Line l = new Line(m.id(), m.hold(), m.from(), m.to(), m.amountMinor(), m.note(), state, day);
        lines.put(l.id(), l);
        journal.line(l);
    }

    /** A movement as the aggregator's books have it. */
    private static Entry entry(HubMirror.Move m) {
        String collection = "hold-" + m.hold();
        return HubMirror.ESCROW.equals(m.to()) && m.id().equals(collection) ? new Entry("COLLECTION", collection, m.from(), m.amountMinor())
                : new Entry(m.id().startsWith("ref-") ? "REFUND" : "PAYOUT", collection, m.to(), m.amountMinor());
    }

    // ---- reconciliation --------------------------------------------------------------------------------------------------

    /**
     * Reads the settlement reports of yesterday, today and every day with something open, and compares each with the
     * journal. Answers how many mismatches are open; an unreadable report throws and leaves them as they are.
     */
    synchronized int reconcile() {
        TreeSet<String> read = new TreeSet<>(List.of(today().minusDays(1).toString(), today().toString()));
        open.values().forEach(m -> read.add(m.day()));
        Map<String, Mismatch> found = new TreeMap<>();
        for (String day : read) compare(day, found);
        found.values().forEach(m -> {
            if (!m.equals(open.put(m.id(), m))) {
                journal.mismatch(m);
                log.accept("escrow mismatch with the aggregator, " + m.id() + " (" + m.day() + "): " + m.reason());
            }
        });
        for (Mismatch m : List.copyOf(open.values())) {
            if (found.containsKey(m.id())) continue;
            open.remove(m.id());
            journal.mismatch(new Mismatch(m.id(), m.day(), m.reason(), false));
            log.accept("escrow mismatch settled: " + m.id());
        }
        forgetSettledDays();
        comparedAtMs = clock.millis();
        return open.size();
    }

    private void compare(String day, Map<String, Mismatch> found) {
        // ours first: a movement booked while the report is on its way is in the report or is looked for the next time
        List<Line> ours = lines.values().stream().filter(l -> day.equals(l.day())).toList();
        HttpResponse<String> r = send(HttpRequest.newBuilder(URI.create(url + "/v1/settlement-reports/" + day)).GET());
        JsonNode report = answer(r);
        if (r.statusCode() != 200 || !day.equals(report.path("day").asText()) || !report.path("entries").isArray())
            throw new IllegalStateException("no settlement report for " + day + ": HTTP " + r.statusCode());
        long sum = report.path("opening_minor").asLong();
        Map<String, Entry> theirs = new LinkedHashMap<>();
        for (JsonNode n : report.path("entries")) {
            String id = n.path("id").asText();
            Entry e = new Entry(n.path("kind").asText(), n.path("collection").asText(), n.path("party").asText(), n.path("amount_minor").asLong());
            sum += "COLLECTION".equals(e.kind()) ? e.amountMinor() : -e.amountMinor();
            Line l = lines.get(id);
            if (theirs.put(id, e) != null) found.put(id, new Mismatch(id, day, "reported twice", true));
            else if (l == null) found.put(id, new Mismatch(id, day, "not in our books: " + e, true));
            else if (!e.equals(entry(l.move()))) found.put(id, new Mismatch(id, day, "reported as " + e + ", ours is " + entry(l.move()), true));
        }
        if (sum != report.path("closing_minor").asLong())
            found.put("balance-" + day, new Mismatch("balance-" + day, day, "the report's own lines come to " + sum + ", not " + report.path("closing_minor").asLong(), true));
        for (Line l : ours) {
            if ("REFUSED".equals(l.state())) found.put(l.id(), new Mismatch(l.id(), day, "refused by the aggregator: " + entry(l.move()), true));
            else if (!theirs.containsKey(l.id())) found.put(l.id(), new Mismatch(l.id(), day, "not in the report: " + entry(l.move()), true));
        }
    }

    private void forgetSettledDays() {
        String yesterday = today().minusDays(1).toString();
        java.util.Set<String> keep = new java.util.HashSet<>();
        open.values().forEach(m -> keep.add(m.day()));
        lines.values().removeIf(l -> l.day() != null && l.day().compareTo(yesterday) < 0 && !keep.contains(l.day()));
    }

    Collection<Mismatch> mismatches() { return List.copyOf(open.values()); }

    /** A mismatch as a person looks at it. {@code retry}: a payout or refund the aggregator refused, which can be sent again. */
    record Shown(String id, String day, String reason, String kind, String party, Long amountMinor, boolean retry) {}

    List<Shown> shown() {
        return open.values().stream().sorted(java.util.Comparator.comparing(Mismatch::day).thenComparing(Mismatch::id)).map(m -> {
            Line l = lines.get(m.id());
            if (l == null) return new Shown(m.id(), m.day(), m.reason(), null, null, null, false);
            Entry e = entry(l.move());
            return new Shown(m.id(), m.day(), m.reason(), e.kind(), e.party(), e.amountMinor(), refusedPayment(l) != null);
        }).toList();
    }

    /**
     * The refused payout or refund with this id; null when there is none. A refused collection is never sent again: whoever
     * was to pay was told that it failed, and pays anew.
     */
    HubMirror.Move refusedPayment(String id) {
        Line l = lines.get(id);
        return l == null ? null : refusedPayment(l);
    }

    private static HubMirror.Move refusedPayment(Line l) {
        return "REFUSED".equals(l.state()) && !"COLLECTION".equals(entry(l.move()).kind()) ? l.move() : null;
    }

    /** It is on its way again: what was open about it is closed, until a later comparison finds something. */
    void sentAgain(String id) {
        Mismatch m = open.remove(id);
        if (m != null) journal.mismatch(new Mismatch(m.id(), m.day(), m.reason(), false));
    }

    /** How long ago the books were last compared (or this process started). */
    double comparedSecondsAgo() { return (clock.millis() - comparedAtMs) / 1000.0; }

    private LocalDate today() { return LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC); }

    private HttpResponse<String> send(HttpRequest.Builder b) {
        try {
            return http.send(b.timeout(Duration.ofSeconds(15)).build(), HttpResponse.BodyHandlers.ofString());
        } catch (java.io.IOException e) {
            throw new IllegalStateException("aggregator unreachable: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }

    /** The answer, if it is the simulator's: nothing else may pass for an aggregator until one is contracted. */
    private static JsonNode answer(HttpResponse<String> r) {
        JsonNode a;
        try {
            a = StateStore.JSON.readTree(r.body());
        } catch (java.io.IOException e) {
            throw new IllegalStateException("aggregator HTTP " + r.statusCode() + " without JSON");
        }
        if (a == null || !a.path("simulated").asBoolean(false)) throw new IllegalStateException("aggregator HTTP " + r.statusCode() + ": not the simulator's answer");
        return a;
    }
}
