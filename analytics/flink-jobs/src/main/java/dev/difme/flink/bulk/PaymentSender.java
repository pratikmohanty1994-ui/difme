package dev.difme.flink.bulk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Sends a released file's records to the payment API (ADR-011), so each one passes the same rate limit, load shedding,
 * limits and saga as any other payment. A record's idempotency key is derived from its id, and its reference is written
 * down before it is sent: an interrupted release continues where it stopped and pays nothing twice.
 */
final class PaymentSender {
    static final int BATCH = 200;
    private static final int PARALLEL = 16, TRIES = 12;
    private static final ObjectMapper JSON = new ObjectMapper();

    record Answer(String ref, String outcome, UUID payment, String reason) {}

    private final URI payments;
    private final Duration firstPause;
    private volatile boolean stop;   // one record ran out of tries: the API is down, so the others need not find out one by one
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();

    PaymentSender(URI payments) { this(payments, Duration.ofMillis(250)); }

    PaymentSender(URI payments, Duration firstPause) {
        this.payments = payments;
        this.firstPause = firstPause;
    }

    void send(Connection db, UUID file, long uploadedAtMs, InputStream validLines) throws Exception {
        db.setAutoCommit(true);
        try (ExecutorService pool = Executors.newFixedThreadPool(PARALLEL);
             BufferedReader r = new BufferedReader(new InputStreamReader(validLines, StandardCharsets.UTF_8))) {
            List<JsonNode> batch = new ArrayList<>(BATCH);
            for (String line; (line = r.readLine()) != null; ) {
                batch.add(JSON.readTree(line));
                if (batch.size() == BATCH) { sendBatch(db, pool, file, uploadedAtMs, batch); batch.clear(); }
            }
            if (!batch.isEmpty()) sendBatch(db, pool, file, uploadedAtMs, batch);
        }
    }

    private void sendBatch(Connection db, ExecutorService pool, UUID file, long at, List<JsonNode> batch) throws Exception {
        Set<String> mine = reserve(db, file, batch);
        List<Future<Answer>> sent = new ArrayList<>(batch.size());
        for (JsonNode n : batch) if (mine.contains(n.path("external_ref").asText())) sent.add(pool.submit(() -> pay(n, at)));
        List<Answer> answers = new ArrayList<>(sent.size());
        Exception failed = null;
        for (Future<Answer> f : sent) {   // record every answer that did arrive before giving up on the rest
            try { Answer a = f.get(); if (a != null) answers.add(a); } catch (java.util.concurrent.ExecutionException e) { failed = (Exception) e.getCause(); }
        }
        record(db, answers);
        if (failed != null) throw failed;
    }

    /** The references this file may send now: new ones, ones refused before, and its own without a recorded answer. */
    private static Set<String> reserve(Connection db, UUID file, List<JsonNode> batch) throws SQLException {
        try (PreparedStatement s = db.prepareStatement("""
                INSERT INTO bulk_ref.processed_ref AS p (external_ref, file_id) SELECT unnest(?), ?
                ON CONFLICT (external_ref) DO UPDATE SET file_id = excluded.file_id, outcome = NULL, reason = NULL, processed_at = now()
                    WHERE p.outcome = 'REFUSED' OR (p.outcome IS NULL AND p.file_id = excluded.file_id)
                RETURNING external_ref""")) {
            s.setArray(1, db.createArrayOf("text", batch.stream().map(n -> n.path("external_ref").asText()).toArray()));
            s.setObject(2, file);
            Set<String> out = new HashSet<>();
            try (ResultSet r = s.executeQuery()) { while (r.next()) out.add(r.getString(1)); }
            return out;
        }
    }

    private static void record(Connection db, List<Answer> answers) throws SQLException {
        try (PreparedStatement s = db.prepareStatement("UPDATE bulk_ref.processed_ref SET outcome = ?, payment_id = ?, reason = ?, processed_at = now() WHERE external_ref = ?")) {
            for (Answer a : answers) {
                s.setString(1, a.outcome());
                s.setObject(2, a.payment(), java.sql.Types.OTHER);
                s.setString(3, a.reason());
                s.setString(4, a.ref());
                s.addBatch();
            }
            s.executeBatch();
        }
    }

    private Answer pay(JsonNode n, long uploadedAtMs) throws Exception {
        String ref = n.path("external_ref").asText();
        String body = JSON.writeValueAsString(Map.of("debitAccountId", n.path("debit_account").asText(), "creditAccountId", n.path("credit_account").asText(),
                "amount", Map.of("amountMinor", n.path("amount_minor").asLong(), "currency", n.path("currency").asText()), "channel", n.path("channel").asText()));
        HttpRequest req = HttpRequest.newBuilder(payments).timeout(Duration.ofSeconds(20)).header("Content-Type", "application/json")
                .header("Idempotency-Key", key(uploadedAtMs, n.path("recordId").asText()).toString()).POST(HttpRequest.BodyPublishers.ofString(body)).build();
        String last = "";
        for (int i = 0; i < TRIES; i++) {
            if (stop) return null;
            if (i > 0) Thread.sleep(Math.min(30_000, firstPause.toMillis() << (i - 1)));
            HttpResponse<String> r;
            try {
                r = http.send(req, HttpResponse.BodyHandlers.ofString());
            } catch (IOException e) {
                last = e.toString();
                continue;   // whether it arrived is unknown; the same key makes the repeat safe
            }
            if (r.statusCode() == 202) return new Answer(ref, "ACCEPTED", UUID.fromString(JSON.readTree(r.body()).path("paymentId").asText()), null);
            if (r.statusCode() == 422) {
                String why = JSON.readTree(r.body()).path("detail").asText("payment rejected");
                return new Answer(ref, "REFUSED", null, why.substring(0, Math.min(300, why.length())));
            }
            last = "the payment API answered " + r.statusCode();
            if (r.statusCode() != 429 && r.statusCode() < 500) break;   // not a matter of waiting
        }
        stop = true;
        throw new IOException(last);
    }

    /** UUIDv7: the upload's time, then the record id's hash. The same record always gives the same key. */
    static UUID key(long uploadedAtMs, String recordId) throws Exception {
        ByteBuffer h = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(recordId.getBytes(StandardCharsets.UTF_8)));
        return new UUID((uploadedAtMs << 16) | 0x7000L | (h.getLong() & 0x0FFFL), 0x8000_0000_0000_0000L | (h.getLong() & 0x3FFF_FFFF_FFFF_FFFFL));
    }
}
