package dev.difme.vc.api;

import dev.difme.vc.ovse.Ovse;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Deletes OVSE consents whose retention ended (ADR-034 §9), on a fixed period ({@code difme.ovse.purge-interval-seconds};
 * 0 turns it off). Each deletion leaves a signed receipt the data principal can fetch.
 */
@ApplicationScoped
public class ConsentPurge {
    private static final Logger LOG = Logger.getLogger(ConsentPurge.class);
    static final int BATCH = 500;

    @Inject Ovse ovse;
    @ConfigProperty(name = "difme.ovse.purge-interval-seconds", defaultValue = "900") long interval;
    private ScheduledExecutorService timer;

    void start(@Observes StartupEvent e) {
        if (interval <= 0) return;
        timer = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("ovse-consent-purge").daemon().factory());
        timer.scheduleWithFixedDelay(this::runOnce, interval, interval, TimeUnit.SECONDS);
    }

    void stop(@Observes ShutdownEvent e) {
        if (timer != null) timer.shutdownNow();
    }

    /** One pass: batches until nothing is due. Errors are logged and the next pass tries again. */
    int runOnce() {
        int total = 0;
        try {
            for (int n; (n = ovse.purgeExpired(BATCH)) > 0; ) {
                total += n;
                if (n < BATCH) break;
            }
            if (total > 0) LOG.infof("deleted %d consents past their retention", total);
        } catch (RuntimeException ex) {
            LOG.warnf("consent purge failed: %s", ex.getMessage());
        }
        return total;
    }
}
