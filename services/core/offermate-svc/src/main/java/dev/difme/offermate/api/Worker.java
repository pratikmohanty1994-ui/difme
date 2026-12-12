package dev.difme.offermate.api;

import dev.difme.offermate.agent.Context;
import dev.difme.offermate.agent.Orders;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.jboss.logging.Logger;

/**
 * Carries approved orders on: reserves them against the allowance, has the exchange buy them, gives reservations
 * back. An approval hands its order over at once; every pass also picks up any order left due (a restart, a
 * downstream that was down). Each order is leased, so replicas never work the same one at once.
 */
@ApplicationScoped
public class Worker {
    static final int BATCH = 20;
    private static final Logger LOG = Logger.getLogger(Worker.class);

    @Inject Context x;
    @Inject Orders orders;
    private final ExecutorService now = Executors.newVirtualThreadPerTaskExecutor();

    void start(@Observes StartupEvent e) {
        orders.kicker(id -> now.execute(() -> carry(id)));
    }

    void stop(@Observes ShutdownEvent e) {
        now.shutdown();
    }

    @Scheduled(every = "${difme.offermate.worker-every:10s}", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void pass() {
        for (String id : x.store().dueOrders(x.now(), BATCH)) carry(id);
    }

    private void carry(String id) {
        try {
            orders.carry(id);
        } catch (RuntimeException e) {
            LOG.errorf(e, "order %s: carried on at the next pass", id);
        }
    }
}
