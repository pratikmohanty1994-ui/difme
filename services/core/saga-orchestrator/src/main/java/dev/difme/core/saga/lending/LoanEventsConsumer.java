package dev.difme.core.saga.lending;

import io.temporal.client.WorkflowClient;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.jboss.logging.Logger;

/**
 * Follows Fineract's loan events on Kafka (ADR-025) and tells the portfolio workflow which loans changed, so the
 * collections queue reflects a repayment or a delinquency change within a minute instead of at the next daily run.
 * Signals are idempotent (a loan refreshed twice is the same), so offsets are committed automatically.
 */
public final class LoanEventsConsumer implements Runnable {
    private static final Logger LOG = Logger.getLogger(LoanEventsConsumer.class);
    private final String bootstrap, topic;
    private final Supplier<WorkflowClient> client;
    private volatile boolean running = true;
    long refreshed;

    public LoanEventsConsumer(String bootstrap, String topic, Supplier<WorkflowClient> client) {
        this.bootstrap = bootstrap;
        this.topic = topic;
        this.client = client;
    }

    public void stop() { running = false; }

    @Override
    public void run() {
        Properties p = new Properties();
        p.put("bootstrap.servers", bootstrap);
        p.put("group.id", "saga-orchestrator-loan-events");
        p.put("auto.offset.reset", "latest");      // a day's history is the daily run's job
        p.put("enable.auto.commit", "true");
        while (running) {
            try (KafkaConsumer<byte[], byte[]> c = new KafkaConsumer<>(p, new ByteArrayDeserializer(), new ByteArrayDeserializer())) {
                c.subscribe(List.of(topic));
                while (running) {
                    var batch = c.poll(Duration.ofSeconds(1));
                    java.util.Set<String> loans = new java.util.TreeSet<>();
                    for (ConsumerRecord<byte[], byte[]> r : batch) {
                        String loan = LoanEvents.refreshes(r.key(), r.value());
                        if (loan != null) loans.add(loan);
                    }
                    if (!loans.isEmpty()) signal(loans, ids -> client.get().newWorkflowStub(PortfolioWorkflow.class, PortfolioWorkflow.ID).loansChanged(ids));
                }
            } catch (RuntimeException e) {
                LOG.warnf("loan events: %s; reconnecting", e.toString());
                try { Thread.sleep(5_000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return; }
            }
        }
    }

    void signal(java.util.Set<String> loans, Consumer<List<String>> send) {
        if (client.get() == null) return;
        try {
            send.accept(List.copyOf(loans));
            refreshed += loans.size();
        } catch (RuntimeException e) {
            LOG.debugf("loan events: refresh of %s not signalled: %s", loans, e.toString());   // no portfolio run yet
        }
    }
}
