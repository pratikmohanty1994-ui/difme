package dev.difme.core.cmd.device;

import io.agroal.api.AgroalDataSource;
import io.quarkus.logging.Log;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Sends what core.push_notice holds to the bank's own push server (ntfy), each notice at least once: two of the same do no
 * harm. A notice names no account, amount or phone: it says that
 * there is something to look at in the app. Topics are never logged.
 */
@ApplicationScoped
public class PushNotices {
    @Inject AgroalDataSource db;
    @ConfigProperty(name = "difme.phones.push-url") Optional<String> url;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    private record Notice(UUID id, String topic, String title, String body) {}

    @Scheduled(every = "${difme.phones.push-every:2s}", delayed = "10s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void send() {
        String base = url.orElse("").strip();
        try (Connection c = db.getConnection()) {
            PhoneLinks.update(c, "DELETE FROM core.push_notice WHERE created_at < now() - interval '12 hours'");
            if (base.isEmpty()) return;
            List<Notice> due;
            c.setReadOnly(true);       // only looks: otherwise the rows it reads are locked against new notices
            try {
                due = PhoneLinks.query(c, "SELECT id, topic, title, body FROM core.push_notice ORDER BY created_at LIMIT 50",
                        r -> new Notice(r.getObject(1, UUID.class), r.getString(2), r.getString(3), r.getString(4)));
            } finally {
                c.setReadOnly(false);
            }
            for (Notice n : due) {
                int status = push(base, n);
                if (status == 0 || status == 429 || status >= 500) return;       // the server is away: all of them wait
                if (status / 100 != 2) Log.errorf("push notice %s: refused with HTTP %d, not sent", n.id(), status);
                PhoneLinks.update(c, "DELETE FROM core.push_notice WHERE id = ?", n.id());
            }
        } catch (SQLException e) {
            Log.warnf("push notices wait: %s", e.toString());
        }
    }

    private int push(String base, Notice n) {
        try {
            return http.send(HttpRequest.newBuilder(URI.create(base + "/" + n.topic())).timeout(Duration.ofSeconds(5)).header("Title", n.title()).header("Priority", "high")
                    .header("Tags", "iphone").POST(HttpRequest.BodyPublishers.ofString(n.body())).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (IOException e) {
            Log.warnf("push notices wait: %s", e.getClass().getSimpleName());
            return 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        }
    }
}
