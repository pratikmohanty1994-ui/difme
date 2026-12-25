package dev.difme.flink.bulk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;

/**
 * Takes one waiting bulk file (ADR-011) and exits; KEDA starts the pod when {@code bulk_ref.file} has work:
 * <ul>
 *   <li>UPLOADED: validates every record with {@link BulkFileJob} in this JVM (the way the published 10M-record figure is
 *       measured), stores the valid records and the error file next to the upload, and leaves the file VALIDATED with its
 *       counts and totals. Nothing is paid.</li>
 *   <li>RELEASED (a second person approved it in the back office): sends each valid record to the payment API
 *       ({@link PaymentSender}).</li>
 * </ul>
 * A claim is a heartbeat: a file whose runner died is taken over after {@link #STALE}, and both steps can be repeated.
 */
public final class BulkRunner {
    static final String STALE = "5 minutes";
    static final int MAX_ATTEMPTS = 5;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Path DMN = Path.of(env("DMN_FILE", "/opt/flink/usrlib/payment-limits.dmn"));

    record Claim(UUID id, String format, boolean release, long uploadedAtMs, int attempts) {}
    record Summary(long valid, long rejected, Map<String, Long> totals) {}

    private final String url, user, password, bucket;
    private final S3Client s3;
    private final Path work;

    BulkRunner(String url, String user, String password, S3Client s3, String bucket, Path work) {
        this.url = url;
        this.user = user;
        this.password = password;
        this.s3 = s3;
        this.bucket = bucket;
        this.work = work;
    }

    public static void main(String[] args) throws Exception {
        S3Client s3 = s3(URI.create(must("S3_ENDPOINT")), must("S3_ACCESS_KEY"), must("S3_SECRET_KEY"));
        boolean ok = new BulkRunner(must("DB_URL"), must("DB_USER"), must("DB_PASSWORD"), s3, env("S3_BUCKET", "bulk"),
                Files.createDirectories(Path.of(env("WORK_DIR", "/work")))).runOne(new PaymentSender(URI.create(must("PAYMENTS_URL"))));
        System.exit(ok ? 0 : 1);   // Flink's embedded cluster leaves threads behind
    }

    /** Plain signed requests: the SDK's default checksum trailers are an AWS extension that other S3 servers may store as content. */
    static S3Client s3(URI endpoint, String key, String secret) {
        return S3Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1).forcePathStyle(true)
                .serviceConfiguration(S3Configuration.builder().chunkedEncodingEnabled(false).build())
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED).responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(key, secret))).build();
    }

    /** False when the file could not be finished this time. */
    boolean runOne(PaymentSender sender) throws Exception {
        Claim c;
        try (Connection db = connect()) { c = claim(db); }
        if (c == null) { System.out.println("no file is waiting"); return true; }
        System.out.printf("file %s: %s, attempt %d%n", c.id(), c.release() ? "release" : "validate", c.attempts());
        var beat = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "heartbeat"); t.setDaemon(true); return t; });
        beat.scheduleAtFixedRate(() -> heartbeat(c.id()), 1, 1, TimeUnit.MINUTES);
        try {
            if (c.release()) release(c, sender); else validate(c);
            return true;
        } catch (Exception e) {
            e.printStackTrace();
            giveBack(c, e);
            return false;
        } finally {
            beat.shutdownNow();
        }
    }

    static Claim claim(Connection db) throws SQLException {
        try (PreparedStatement s = db.prepareStatement("""
                UPDATE bulk_ref.file SET status = CASE status WHEN 'UPLOADED' THEN 'VALIDATING' WHEN 'RELEASED' THEN 'RELEASING' ELSE status END,
                       claimed_at = now(), attempts = attempts + 1
                WHERE file_id = (SELECT file_id FROM bulk_ref.file WHERE status IN ('UPLOADED', 'RELEASED')
                                    OR (status IN ('VALIDATING', 'RELEASING') AND claimed_at < now() - interval '%s')
                                 ORDER BY uploaded_at LIMIT 1 FOR UPDATE SKIP LOCKED)
                RETURNING file_id, format, status = 'RELEASING', (extract(epoch FROM uploaded_at) * 1000)::bigint, attempts""".formatted(STALE));
             ResultSet r = s.executeQuery()) {
            return r.next() ? new Claim(r.getObject(1, UUID.class), r.getString(2), r.getBoolean(3), r.getLong(4), r.getInt(5)) : null;
        }
    }

    /**
     * The lookups may read a state up to {@code yb_follower_read_staleness_ms} old. Validation starts once that state is no
     * older than the upload: an account opened before it is known, a reference paid before it is refused. The database's own
     * clock on both sides, and a second for the clocks of its nodes. PostgreSQL has no such setting and no wait.
     */
    static long waitMs(Connection db, UUID file) throws SQLException {
        try (PreparedStatement s = db.prepareStatement("""
                SELECT ceil(g.setting::numeric + 1000 - extract(epoch FROM now() - f.uploaded_at) * 1000)::bigint
                FROM pg_settings g, bulk_ref.file f WHERE g.name = 'yb_follower_read_staleness_ms' AND f.file_id = ?""")) {
            s.setObject(1, file);
            try (ResultSet r = s.executeQuery()) { return r.next() ? Math.max(0, r.getLong(1)) : 0; }
        }
    }

    private void validate(Claim c) throws Exception {
        Path dir = Files.createDirectories(work.resolve(c.id().toString()));
        Path input = dir.resolve("input");
        Files.deleteIfExists(input);
        s3.getObject(b -> b.bucket(bucket).key(key(c, "input")), input);
        String format = c.format();
        if ("xlsx".equals(format)) {   // Excel cannot be read in parallel: one pass to CSV first
            Path csv = dir.resolve("input.csv");
            try (InputStream in = Files.newInputStream(input)) { ExcelToCsv.convert(in, csv, 0); }
            input = csv;
            format = "csv";
        }
        long wait;
        try (Connection db = connect()) { wait = waitMs(db, c.id()); }
        if (wait > 0) {
            System.out.printf("file %s: %d ms until the lookups see its upload%n", c.id(), wait);
            Thread.sleep(wait);
        }
        Path out = dir.resolve("out-" + c.attempts());
        int parallelism = Integer.parseInt(env("PARALLELISM", "2"));
        BulkFileJob.runLocal(new BulkFileJob.Options(input.toUri().toString(), format, PaymentFileRules.COLUMNS, "", true, Files.readString(DMN),
                1000, parallelism, out.toUri().toString(), "file", "", ""), new JdbcReferenceStore(url, user, password), env("MANAGED_MEMORY", "512m"));

        Path valid = dir.resolve("valid.jsonl"), errors = dir.resolve("errors.csv");
        Summary s = collect(out, valid, errors);
        if (s.valid() + s.rejected() == 0) throw new IllegalArgumentException("the file has no records");
        s3.putObject(b -> b.bucket(bucket).key(key(c, "valid.jsonl")), RequestBody.fromFile(valid));
        s3.putObject(b -> b.bucket(bucket).key(key(c, "errors.csv")).contentType("text/csv"), RequestBody.fromFile(errors));
        update("UPDATE bulk_ref.file SET status = 'VALIDATED', attempts = 0, error = NULL, valid = ?, rejected = ?, totals = ? WHERE file_id = ? AND status = 'VALIDATING'",
                s.valid(), s.rejected(), JSON.writeValueAsString(s.totals()), c.id());
        System.out.printf("file %s: %d valid, %d rejected, %s%n", c.id(), s.valid(), s.rejected(), s.totals());
    }

    /** Joins the job's part files, and counts what is in them rather than trusting a second source. */
    static Summary collect(Path out, Path valid, Path errors) throws IOException {
        Map<String, Long> totals = new TreeMap<>();
        long ok = 0, bad = 0;
        try (BufferedWriter w = Files.newBufferedWriter(valid)) {
            for (Path p : parts(out.resolve("valid"))) try (BufferedReader r = Files.newBufferedReader(p)) {
                for (String line; (line = r.readLine()) != null; ok++) {
                    JsonNode n = JSON.readTree(line);
                    totals.merge(n.path("currency").asText(), n.path("amount_minor").asLong(), Math::addExact);
                    w.write(line);
                    w.newLine();
                }
            }
        }
        try (BufferedWriter w = Files.newBufferedWriter(errors)) {
            w.write("byte_offset,reasons,record");
            w.newLine();
            for (Path p : parts(out.resolve("errors"))) try (BufferedReader r = Files.newBufferedReader(p)) {
                for (String line; (line = r.readLine()) != null; bad++) { w.write(line); w.newLine(); }
            }
        }
        return new Summary(ok, bad, totals);
    }

    private static List<Path> parts(Path dir) throws IOException {
        if (!Files.exists(dir)) return List.of();
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(Files::isRegularFile).filter(p -> !p.getFileName().toString().startsWith(".")).sorted().toList();
        }
    }

    private void release(Claim c, PaymentSender sender) throws Exception {
        try (Connection db = connect(); InputStream in = s3.getObject(b -> b.bucket(bucket).key(key(c, "valid.jsonl")))) {
            sender.send(db, c.id(), c.uploadedAtMs(), in);
        }
        // Counted from the table, so a release that was interrupted and resumed adds up; a valid record without a row of this
        // file had a reference another file used in the meantime.
        update("""
                UPDATE bulk_ref.file f SET status = 'DONE', finished_at = now(), error = NULL,
                       accepted = (SELECT count(*) FROM bulk_ref.processed_ref p WHERE p.file_id = f.file_id AND p.outcome = 'ACCEPTED'),
                       refused = f.valid - (SELECT count(*) FROM bulk_ref.processed_ref p WHERE p.file_id = f.file_id AND p.outcome = 'ACCEPTED')
                WHERE f.file_id = ? AND f.status = 'RELEASING'""", c.id());
    }

    /** A file that keeps failing stops as FAILED before its release, and stays claimed for another try after it. */
    private void giveBack(Claim c, Exception e) throws SQLException {
        String why = String.valueOf(e.getMessage() == null ? e : e.getMessage());
        why = why.substring(0, Math.min(500, why.length()));
        if (!c.release() && (e instanceof IllegalArgumentException || c.attempts() >= MAX_ATTEMPTS)) {
            update("UPDATE bulk_ref.file SET status = 'FAILED', error = ?, finished_at = now() WHERE file_id = ? AND status = 'VALIDATING'", why, c.id());
        } else {
            update("UPDATE bulk_ref.file SET error = ? WHERE file_id = ?", why, c.id());
        }
    }

    private void heartbeat(UUID id) {
        try {
            update("UPDATE bulk_ref.file SET claimed_at = now() WHERE file_id = ?", id);
        } catch (Exception e) {
            System.err.println("heartbeat failed: " + e.getMessage());   // the next one may work; an executor drops a task that throws
        }
    }

    private void update(String sql, Object... args) throws SQLException {
        try (Connection db = connect(); PreparedStatement s = db.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
            s.executeUpdate();
        }
    }

    private Connection connect() throws SQLException { return DriverManager.getConnection(url, user, password); }

    static String key(Claim c, String name) { return c.id() + "/" + name; }

    static String env(String k, String or) { String v = System.getenv(k); return v == null || v.isBlank() ? or : v; }

    static String must(String k) {
        String v = System.getenv(k);
        if (v == null || v.isBlank()) throw new IllegalStateException(k + " is not set");
        return v;
    }
}
