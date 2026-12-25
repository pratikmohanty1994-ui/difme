package dev.difme.flink.bulk;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

/** Upload to payment on a real PostgreSQL with cmd-svc's own migration; the object store and the payment API are stand-ins. */
@EnabledIfEnvironmentVariable(named = "BULK_TEST_DB", matches = ".+", disabledReason = "needs an empty PostgreSQL: BULK_TEST_DB=jdbc:postgresql://…?user=…")
class BulkRunnerTest {
    private static final String DB = System.getenv("BULK_TEST_DB");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String A = "00000000-0000-4000-8000-00000000000a", B = "00000000-0000-4000-8000-00000000000b", FROZEN = "00000000-0000-4000-8000-00000000000f";
    private static final String HEADER = "external_ref,debit_account,credit_account,amount_minor,currency,channel\n";

    @TempDir Path dir;
    private HttpServer http;
    private final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    private final Map<String, String> paid = new ConcurrentHashMap<>();     // idempotency key -> body
    private final Map<String, AtomicInteger> asked = new ConcurrentHashMap<>();
    private volatile boolean down;

    @BeforeEach
    void start() throws Exception {
        sql("DROP SCHEMA IF EXISTS bulk_ref CASCADE", "DO $$ BEGIN CREATE ROLE difme_bulk; EXCEPTION WHEN duplicate_object THEN NULL; END $$",
                Files.readString(Path.of("../../services/core/cmd-svc/src/main/resources/db/migration/V6__bulk_files.sql")),
                "INSERT INTO bulk_ref.account VALUES ('" + A + "','INR','LOW'),('" + B + "','INR','HIGH'),('" + FROZEN + "','INR','LOW')",
                "INSERT INTO bulk_ref.account_status VALUES ('" + A + "','ACTIVE'),('" + B + "','ACTIVE'),('" + FROZEN + "','FROZEN')");
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.setExecutor(Executors.newCachedThreadPool());
        http.createContext("/bulk/", this::s3);
        http.createContext("/v1/payments", this::pay);
        http.start();
    }

    @AfterEach
    void stop() { http.stop(0); }

    private void s3(HttpExchange x) throws java.io.IOException {
        String k = x.getRequestURI().getPath();
        byte[] b = new byte[0];
        int code = 200;
        if ("PUT".equals(x.getRequestMethod())) objects.put(k, x.getRequestBody().readAllBytes());
        else if (objects.containsKey(k)) b = objects.get(k);
        else code = 404;
        x.getResponseHeaders().set("ETag", "\"0\"");
        x.sendResponseHeaders(code, b.length == 0 ? -1 : b.length);
        x.getResponseBody().write(b);
        x.close();
    }

    /** Refuses ref R-refused, answers 429 first for R-busy, takes R-lost's payment but drops the connection once. */
    private void pay(HttpExchange x) throws java.io.IOException {
        String key = x.getRequestHeaders().getFirst("Idempotency-Key"), body = new String(x.getRequestBody().readAllBytes());
        long amount = JSON.readTree(body).at("/amount/amountMinor").asLong();
        int n = asked.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
        if (down) { answer(x, 503, "{}"); return; }
        if (amount == 422) { answer(x, 422, "{\"detail\":\"payment rejected\"}"); return; }
        if (amount == 429 && n == 1) { answer(x, 429, "{}"); return; }
        paid.putIfAbsent(key, body);
        if (amount == 500 && n == 1) { x.close(); return; }
        answer(x, 202, "{\"paymentId\":\"" + UUID.nameUUIDFromBytes(key.getBytes()) + "\",\"status\":\"ACCEPTED\"}");
    }

    private static void answer(HttpExchange x, int code, String body) throws java.io.IOException {
        x.sendResponseHeaders(code, body.length());
        x.getResponseBody().write(body.getBytes());
        x.close();
    }

    private UUID upload(String csv, String format, String sha) throws Exception {
        UUID id = UUID.randomUUID();
        objects.put("/bulk/" + id + "/input", csv.getBytes());
        sql("INSERT INTO bulk_ref.file (file_id, name, format, sha256, size_bytes, status, uploaded_by) VALUES ('" + id + "','f','" + format + "','" + sha + "',1,'UPLOADED','asha')");
        return id;
    }

    private boolean run() throws Exception {
        URI at = URI.create("http://127.0.0.1:" + http.getAddress().getPort());
        return new BulkRunner(DB, null, null, BulkRunner.s3(at, "k", "s"), "bulk", dir).runOne(new PaymentSender(at.resolve("/v1/payments"), Duration.ofMillis(1)));
    }

    @Test
    void fromUploadToPaymentOnce() throws Exception {
        UUID id = upload(HEADER + line("R1", A, B, 1000) + line("R-refused", A, B, 422) + line("R-busy", A, B, 429) + line("R-lost", A, B, 500)
                + line("=cmd()", FROZEN, B, 1000) + line("R6", B, A, 1_000_001) + line("R1", A, B, 1000), "csv", "1");
        assertTrue(run());
        JsonNode f = file(id);
        assertEquals("VALIDATED", f.path("status").asText(), f.toString());
        assertEquals("4 3 {\"INR\":2351}", f.path("valid").asInt() + " " + f.path("rejected").asInt() + " " + f.path("totals").asText());
        String errors = new String(objects.get("/bulk/" + id + "/errors.csv"));
        for (String why : new String[] {"debit account is FROZEN", "exceeds daily limit 1000000", "duplicate external_ref"}) assertTrue(errors.contains(why), errors);
        assertTrue(errors.contains(",\"'=cmd(),"), errors);
        assertTrue(paid.isEmpty(), "nothing is paid before the release");
        assertTrue(run());
        assertTrue(paid.isEmpty(), "a validated file waits for a person");

        assertThrows(SQLException.class, () -> sql("UPDATE bulk_ref.file SET status = 'RELEASED', decided_by = 'asha' WHERE file_id = '" + id + "'"), "not by who uploaded it");
        assertThrows(SQLException.class, () -> sql("UPDATE bulk_ref.file SET status = 'RELEASED' WHERE file_id = '" + id + "'"), "not by nobody");
        sql("UPDATE bulk_ref.file SET status = 'RELEASED', decided_by = 'ravi', decided_at = now() WHERE file_id = '" + id + "'");
        assertTrue(run());
        f = file(id);
        assertEquals("DONE 3 1", f.path("status").asText() + " " + f.path("accepted").asInt() + " " + f.path("refused").asInt());
        assertEquals(3, paid.size());
        for (String key : paid.keySet()) assertTrue(key.matches("[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"), key);

        // the same references in another file: already paid ones are rejected, the refused one may come again
        UUID again = upload(HEADER + line("R-busy", A, B, 1000) + line("R-refused", A, B, 1000), "csv", "2");
        assertTrue(run());
        assertEquals("1 1", file(again).path("valid").asInt() + " " + file(again).path("rejected").asInt());
    }

    @Test
    void anInterruptedReleaseContinues() throws Exception {
        StringBuilder csv = new StringBuilder(HEADER);
        for (int i = 0; i < 450; i++) csv.append(line("S" + i, A, B, 1000 + i));
        UUID id = upload(csv.toString(), "csv", "3");
        assertTrue(run());
        sql("UPDATE bulk_ref.file SET status = 'RELEASED', decided_by = 'ravi' WHERE file_id = '" + id + "'");
        down = true;
        assertFalse(run());
        assertEquals("RELEASING", file(id).path("status").asText());
        assertTrue(file(id).path("error").asText().contains("503"));
        down = false;
        assertTrue(run());
        assertEquals(0, paid.size(), "a live claim is left alone");
        // a runner that died half way: some paid with the answer recorded, some paid without
        sql("UPDATE bulk_ref.file SET claimed_at = now() - interval '6 minutes' WHERE file_id = '" + id + "'");
        assertTrue(run());
        assertEquals(450, paid.size());
        sql("UPDATE bulk_ref.processed_ref SET outcome = NULL WHERE external_ref LIKE 'S1%'",
                "UPDATE bulk_ref.file SET status = 'RELEASING', claimed_at = now() - interval '6 minutes' WHERE file_id = '" + id + "'");
        assertTrue(run());
        assertEquals(450, paid.size(), "the same records have the same keys");
        assertEquals("DONE 450 0", file(id).path("status").asText() + " " + file(id).path("accepted").asInt() + " " + file(id).path("refused").asInt());
    }

    @Test
    void onlyALaggingDatabaseIsWaitedFor() throws Exception {
        UUID id = upload(HEADER, "csv", "5");
        boolean lagging = one("SELECT 1 FROM pg_settings WHERE name = 'yb_follower_read_staleness_ms'") != null;
        try (Connection c = DriverManager.getConnection(DB)) {
            long now = BulkRunner.waitMs(c, id);
            assertTrue(lagging ? now > 25_000 && now <= 31_000 : now == 0, now + " ms");
            sql("UPDATE bulk_ref.file SET uploaded_at = now() - interval '2 minutes' WHERE file_id = '" + id + "'");
            assertEquals(0, BulkRunner.waitMs(c, id));
        }
    }

    @Test
    void aFileWithoutRecordsFails() throws Exception {
        UUID id = upload(HEADER, "csv", "4");
        assertFalse(run());
        assertEquals("FAILED the file has no records", file(id).path("status").asText() + " " + file(id).path("error").asText());
        upload(HEADER, "csv", "4");   // and may be uploaded again
    }

    private static String line(String ref, String debit, String credit, long amount) { return ref + "," + debit + "," + credit + "," + amount + ",INR,MOBILE\n"; }

    private static JsonNode file(UUID id) throws Exception { return JSON.readTree(one("SELECT row_to_json(f)::text FROM bulk_ref.file f WHERE file_id = '" + id + "'")); }

    private static String one(String q) throws SQLException {
        try (Connection c = DriverManager.getConnection(DB); ResultSet r = c.createStatement().executeQuery(q)) { return r.next() ? r.getString(1) : null; }
    }

    private static void sql(String... all) throws SQLException {
        try (Connection c = DriverManager.getConnection(DB)) { for (String q : all) c.createStatement().execute(q); }
    }
}
