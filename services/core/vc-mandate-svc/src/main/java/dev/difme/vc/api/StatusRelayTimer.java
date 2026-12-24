package dev.difme.vc.api;

import dev.difme.vc.mandate.StatusRelay;
import dev.difme.vc.store.Db;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/** Runs {@link StatusRelay} once a second; after a failure it waits longer each time, up to a minute. Off without a broker. */
@ApplicationScoped
public class StatusRelayTimer {
    private static final Logger LOG = Logger.getLogger(StatusRelayTimer.class);
    static final long PERIOD_MS = 1_000, MAX_BACKOFF_MS = 60_000;

    @Inject Db db;
    @ConfigProperty(name = "difme.vc.events.bootstrap") Optional<String> bootstrap;
    private StatusRelay.Sink sink;
    private Thread thread;

    void start(@Observes StartupEvent e) {
        if (bootstrap.isEmpty()) return;
        sink = StatusRelay.kafka(bootstrap.get());
        StatusRelay relay = new StatusRelay(db, sink);
        thread = Thread.ofPlatform().name("mandate-status-relay").daemon().start(() -> {
            long wait = PERIOD_MS;
            while (true) {
                try {
                    Thread.sleep(wait);
                    relay.runOnce();
                    wait = PERIOD_MS;
                } catch (InterruptedException stop) {
                    return;
                } catch (Exception x) {
                    wait = Math.min(MAX_BACKOFF_MS, wait * 2);
                    LOG.warnf("mandates.status.v1: not sent (%s); events wait in the outbox, next try in %d ms", x.getMessage(), wait);
                }
            }
        });
    }

    void stop(@Observes ShutdownEvent e) throws InterruptedException {
        if (thread == null) return;
        thread.interrupt();
        thread.join(3_000);
        sink.close();
    }
}
