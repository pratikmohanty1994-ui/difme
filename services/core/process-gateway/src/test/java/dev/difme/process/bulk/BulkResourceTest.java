package dev.difme.process.bulk;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import dev.difme.process.bulk.BulkFiles.View;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.core.Response;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;

/** Who may do what with a bulk file, on a real PostgreSQL with cmd-svc's migration; the object store is a stand-in. */
@EnabledIfEnvironmentVariable(named = "BULK_TEST_DB", matches = ".+", disabledReason = "needs an empty PostgreSQL: BULK_TEST_DB=jdbc:postgresql://…?user=…")
class BulkResourceTest {
    private static final String ASHA = token("asha", "ops"), RAVI = token("ravi", "settlements");
    private final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    private final PGSimpleDataSource db = new PGSimpleDataSource();
    private final BulkResource api = new BulkResource();
    private HttpServer store;

    private static String token(String user, String group) { return token("{\"preferred_username\":\"" + user + "\",\"groups\":[\"/" + group + "\"]}"); }
    private static String token(String claims) { return "Bearer e30." + Base64.getUrlEncoder().withoutPadding().encodeToString(claims.getBytes()) + ".sig"; }

    @BeforeEach
    void start() throws Exception {
        db.setUrl(System.getenv("BULK_TEST_DB"));
        sql("DROP SCHEMA IF EXISTS bulk_ref CASCADE");
        sql("DO $$ BEGIN CREATE ROLE difme_bulk; EXCEPTION WHEN duplicate_object THEN NULL; END $$");
        sql(Files.readString(Path.of("../cmd-svc/src/main/resources/db/migration/V6__bulk_files.sql")));
        store = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        store.createContext("/", x -> {
            String k = x.getRequestURI().getPath();
            byte[] b = objects.getOrDefault(k, new byte[0]);
            switch (x.getRequestMethod()) {
                case "PUT" -> { objects.put(k, x.getRequestBody().readAllBytes()); b = new byte[0]; }
                case "DELETE" -> { objects.remove(k); b = new byte[0]; }
                default -> { }
            }
            x.sendResponseHeaders(200, b.length == 0 ? -1 : b.length);
            x.getResponseBody().write(b);
            x.close();
        });
        store.start();
        BulkFiles files = new BulkFiles();
        files.db = (javax.sql.DataSource) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {javax.sql.DataSource.class}, (p, m, a) -> {
            Connection c = db.getConnection();
            c.createStatement().execute("SET ROLE difme_bulk");   // with the grants the migration gives, no more
            return c;
        });
        files.endpoint = "http://127.0.0.1:" + store.getAddress().getPort();
        files.bucket = "bulk";
        files.accessKey = files.secretKey = Optional.of("k");
        files.open();
        api.files = files;
    }

    @AfterEach
    void stop() { store.stop(0); api.files.close(); }

    private Response upload(String who, String body) throws Exception {
        InputStream in = new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
        return api.upload(who, "march.csv", "csv", in);
    }

    private int decide(String who, String id, String what) throws Exception { return api.decide(who, UUID.fromString(id), new BulkResource.Decision(what)).getStatus(); }

    @Test
    void oneUploadsAnotherReleases() throws Exception {
        Response r = upload(ASHA, "a,b\n");
        assertEquals(201, r.getStatus());
        View f = (View) r.getEntity();
        assertEquals("UPLOADED asha 4", f.status() + " " + f.uploadedBy() + " " + f.sizeBytes());
        assertEquals("a,b\n", new String(objects.get("/bulk/" + f.fileId() + "/input")));
        assertEquals(409, upload(RAVI, "a,b\n").getStatus(), "the same content once");
        assertEquals(1, objects.size());
        assertEquals(409, decide(RAVI, f.fileId(), "RELEASE"), "not before it is validated");
        assertEquals(409, api.errors(RAVI, UUID.fromString(f.fileId())).getStatus());

        sql("UPDATE bulk_ref.file SET status = 'VALIDATED', valid = 0, rejected = 3");
        assertEquals(409, decide(RAVI, f.fileId(), "RELEASE"), "nothing in it to pay");
        sql("UPDATE bulk_ref.file SET valid = 2, rejected = 1, totals = '{\"INR\":5}'");
        assertEquals(403, decide(ASHA, f.fileId(), "RELEASE"), "not who uploaded it");
        assertEquals(422, decide(RAVI, f.fileId(), "PAY"));
        assertEquals(200, decide(RAVI, f.fileId(), "RELEASE"));
        assertEquals(409, decide(RAVI, f.fileId(), "RELEASE"), "once");
        assertEquals(409, decide(RAVI, f.fileId(), "DISCARD"), "and for good");
        f = api.list(ASHA).getFirst();
        assertEquals("RELEASED ravi 2 1 {\"INR\":5}", f.status() + " " + f.decidedBy() + " " + f.valid() + " " + f.rejected() + " " + f.totals());
        objects.put("/bulk/" + f.fileId() + "/errors.csv", "x".getBytes());
        assertArrayEquals("x".getBytes(), ((InputStream) api.errors(RAVI, UUID.fromString(f.fileId())).getEntity()).readAllBytes());
    }

    @Test
    void aDiscardedFileMayComeAgain() throws Exception {
        View f = (View) upload(ASHA, "a").getEntity();
        sql("UPDATE bulk_ref.file SET status = 'VALIDATED', valid = 1, rejected = 0");
        assertEquals(200, decide(ASHA, f.fileId(), "DISCARD"));
        assertEquals(201, upload(ASHA, "a").getStatus());
    }

    @Test
    void onlyStaffAndOnlyInPerson() throws Exception {
        for (String who : new String[] {null, token("kim", "analytics"), token("{\"preferred_username\":\"ravi\",\"groups\":[\"/ops\"],\"act\":{\"sub\":\"agent-1\"}}")}) {
            assertThrows(ForbiddenException.class, () -> upload(who, "a"));
            assertThrows(ForbiddenException.class, () -> api.list(who));
            assertThrows(ForbiddenException.class, () -> decide(who, UUID.randomUUID().toString(), "RELEASE"));
        }
        assertEquals(422, api.upload(ASHA, "x", "exe", InputStream.nullInputStream()).getStatus());
        assertEquals(422, api.upload(ASHA, "x", "csv", InputStream.nullInputStream()).getStatus());
        assertTrue(objects.isEmpty());
    }

    private void sql(String q) throws SQLException { try (Connection c = db.getConnection()) { c.createStatement().execute(q); } }
}
