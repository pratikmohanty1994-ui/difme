package dev.difme.process.bulk;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;

/**
 * Bulk payment files as the back office sees them (ADR-011): the file in the object store, its state in
 * {@code bulk_ref.file} (cmd-svc's migration V6; this service signs in as difme_bulk). BulkRunner does the work between
 * the states; here a person uploads, looks and decides.
 */
@ApplicationScoped
public class BulkFiles {
    public record View(String fileId, String name, String format, long sizeBytes, String status, String uploadedBy, String uploadedAt,
                       String decidedBy, String decidedAt, Long valid, Long rejected, String totals, Long accepted, Long refused, String error) {}

    private static final String COLUMNS = "file_id, name, format, size_bytes, status, uploaded_by, uploaded_at, decided_by, decided_at, valid, rejected, totals, accepted, refused, error";

    @Inject DataSource db;
    @ConfigProperty(name = "difme.bulk.s3.endpoint") String endpoint;
    @ConfigProperty(name = "difme.bulk.s3.bucket") String bucket;
    @ConfigProperty(name = "difme.bulk.s3.access-key") Optional<String> accessKey;
    @ConfigProperty(name = "difme.bulk.s3.secret-key") Optional<String> secretKey;
    private S3Client s3;

    @PostConstruct
    void open() {
        // Plain signed requests, as BulkRunner's: the SDK's checksum trailers are an AWS extension.
        s3 = S3Client.builder().endpointOverride(URI.create(endpoint)).region(Region.US_EAST_1).forcePathStyle(true)
                .serviceConfiguration(S3Configuration.builder().chunkedEncodingEnabled(false).build())
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED).responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey.orElse("none"), secretKey.orElse("none")))).build();
    }

    @PreDestroy
    void close() { s3.close(); }

    /** Stores the file, then the row that makes it wait for the runner. Empty when the same content is already here. */
    Optional<View> add(Path file, long size, String sha256, String name, String format, String user) throws SQLException {
        if (!query("SELECT " + COLUMNS + " FROM bulk_ref.file WHERE sha256 = ? AND status NOT IN ('DISCARDED', 'FAILED')", sha256).isEmpty()) return Optional.empty();
        UUID id = UUID.randomUUID();
        String key = id + "/input";
        s3.putObject(b -> b.bucket(bucket).key(key), RequestBody.fromFile(file));
        List<View> added = query("INSERT INTO bulk_ref.file (file_id, name, format, sha256, size_bytes, status, uploaded_by) VALUES (?, ?, ?, ?, ?, 'UPLOADED', ?) "
                + "ON CONFLICT (sha256) WHERE status NOT IN ('DISCARDED', 'FAILED') DO NOTHING RETURNING " + COLUMNS, id, name, format, sha256, size, user);
        if (added.isEmpty()) s3.deleteObject(b -> b.bucket(bucket).key(key));   // someone else uploaded it in the same moment
        return added.stream().findFirst();
    }

    List<View> recent() throws SQLException {
        return query("SELECT " + COLUMNS + " FROM bulk_ref.file ORDER BY uploaded_at DESC LIMIT 100");
    }

    Optional<View> one(UUID id) throws SQLException {
        return query("SELECT " + COLUMNS + " FROM bulk_ref.file WHERE file_id = ?", id).stream().findFirst();
    }

    /** One statement decides, so two people pressing at once cannot both win; the table refuses the uploader as well. */
    boolean release(UUID id, String user) throws SQLException {
        return !query("UPDATE bulk_ref.file SET status = 'RELEASED', decided_by = ?, decided_at = now() WHERE file_id = ? AND status = 'VALIDATED' "
                + "AND valid > 0 AND uploaded_by <> ? RETURNING " + COLUMNS, user, id, user).isEmpty();
    }

    /** Anyone allowed here may withdraw a file nobody released, the uploader included (then no second name is recorded). */
    boolean discard(UUID id, String user) throws SQLException {
        return !query("UPDATE bulk_ref.file SET status = 'DISCARDED', decided_by = nullif(?, uploaded_by), decided_at = now(), finished_at = now() "
                + "WHERE file_id = ? AND status = 'VALIDATED' RETURNING " + COLUMNS, user, id).isEmpty();
    }

    InputStream errors(UUID id) { return s3.getObject(b -> b.bucket(bucket).key(id + "/errors.csv")); }

    private List<View> query(String sql, Object... args) throws SQLException {
        try (Connection c = db.getConnection(); PreparedStatement s = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
            List<View> out = new ArrayList<>();
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    out.add(new View(r.getString("file_id"), r.getString("name"), r.getString("format"), r.getLong("size_bytes"), r.getString("status"),
                            r.getString("uploaded_by"), time(r, "uploaded_at"), r.getString("decided_by"), time(r, "decided_at"), r.getObject("valid", Long.class),
                            r.getObject("rejected", Long.class), r.getString("totals"), r.getObject("accepted", Long.class), r.getObject("refused", Long.class), r.getString("error")));
                }
            }
            return out;
        }
    }

    private static String time(ResultSet r, String column) throws SQLException {
        var t = r.getTimestamp(column);
        return t == null ? null : t.toInstant().toString();
    }
}
