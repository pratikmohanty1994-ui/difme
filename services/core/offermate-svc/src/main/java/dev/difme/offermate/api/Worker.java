package dev.difme.offermate.api;

import dev.difme.offermate.agent.Bills;
import dev.difme.offermate.agent.Cashbacks;
import dev.difme.offermate.agent.Context;
import dev.difme.offermate.agent.LiveOffers;
import dev.difme.offermate.agent.Orders;
import dev.difme.offermate.agent.Runs;
import dev.difme.offermate.ports.Ports;
import dev.difme.offermate.store.Store;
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
 * Pays the household bills the shopper set a limit for, and carries on the runs an agent works by itself (inside a budget, or waiting for a price; the shopper need not be
 * looking), and approved orders: reserves them against the allowance, has the exchange buy them, gives reservations back. An approval hands its order over at once; every pass also picks up any order left due (a restart, a
 * downstream that was down). Each order is leased, so replicas never work the same one at once.
 */
@ApplicationScoped
public class Worker {
    static final int BATCH = 20;
    private static final Logger LOG = Logger.getLogger(Worker.class);

    @Inject Context x;
    @Inject Orders orders;
    @Inject Runs runs;
    @Inject dev.difme.offermate.agent.Allowances allowances;
    @Inject Bills bills;
    @Inject Cashbacks cashbacks;
    @Inject Ports.OfferFeed feed;
    @Inject LiveOffers live;
    private final ExecutorService now = Executors.newVirtualThreadPerTaskExecutor();

    void start(@Observes StartupEvent e) {
        orders.kicker(id -> now.execute(() -> carry(id)));
    }

    void stop(@Observes ShutdownEvent e) {
        now.shutdown();
    }

    @Scheduled(every = "${difme.offermate.worker-every:10s}", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void pass() {
        for (Store.AutoRun r : x.store().dueAutoRuns(x.now(), BATCH)) {
            try {
                runs.carry(r.customer(), r.id());
            } catch (RuntimeException e) {
                LOG.errorf(e, "run %s: carried on at the next pass", r.id());
            }
        }
        for (String id : x.store().dueOrders(x.now(), BATCH)) carry(id);
        for (Store.DueBill b : x.store().dueBills(x.now(), BATCH)) {
            try {
                bills.carry(b.customer(), b.id());
            } catch (RuntimeException e) {
                LOG.warnf("bill %s: carried on at the next pass: %s", b.id(), e.getMessage());
            }
        }
        for (String id : x.store().dueWithdrawals(x.now(), BATCH)) {
            try {
                cashbacks.carry(id);
            } catch (RuntimeException e) {
                LOG.errorf(e, "cashback %s: carried on at a later pass", id);
            }
        }
    }

    @Scheduled(every = "1h", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void remind() {
        allowances.remind();
    }

    /** The banks' live offers; when the feed can't be read, those known stay until they end or are too old. */
    @Scheduled(every = "${difme.offermate.offers-every:30m}", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void offers() {
        try {
            var read = feed.read();
            if (read != null) LOG.infof("live bank offers: %d count", live.accept(read));
        } catch (RuntimeException e) {
            LOG.warnf("live bank offers not read: %s", e.getMessage());
        }
    }

    private void carry(String id) {
        try {
            orders.carry(id);
        } catch (RuntimeException e) {
            LOG.errorf(e, "order %s: carried on at the next pass", id);
        }
    }
}
