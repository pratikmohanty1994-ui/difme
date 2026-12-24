package dev.difme.core.cmd.app;

import dev.difme.core.common.Uuid7;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.UUID;
import java.util.function.Supplier;

/** How accepted payments end and how long the steps take: what the alerts, dashboards and the canary gate read (ADR-017). */
@ApplicationScoped
public class PaymentMetrics {
    public enum End { COMPLETED, REJECTED, COMPENSATED }

    /** Upper bounds in ms; the alerts' own limits (400 ms canary, 500 ms settlement) are among them, so they are exact. */
    private static final double[] BOUNDS = Arrays.stream(new long[] {1, 2, 5, 10, 15, 25, 50, 100, 200, 400, 500, 1000, 2500, 5000, 30000})
            .mapToDouble(ms -> Duration.ofMillis(ms).toNanos()).toArray();

    @Inject MeterRegistry metrics;

    /** Once a payment's last event is recorded. A retried step may count it twice; the rates allow for that. */
    public void ended(UUID paymentId, End end, String targetBank, Instant now) {
        String route = targetBank == null ? "own" : "interbank";
        metrics.counter("difme_payments_ended_total", "outcome", end.name().toLowerCase(java.util.Locale.ROOT), "route", route).increment();
        if (end != End.COMPLETED) return;
        Duration took = Duration.between(Uuid7.timestampOf(paymentId), now);   // the id carries the time it was accepted
        metrics.timer("difme_settlement_lag_seconds", "route", route).record(took.isNegative() ? Duration.ZERO : took);
    }

    /** Times {@code step}, failures included. */
    public <T> T timed(String name, Supplier<T> step) {
        Timer.Sample s = Timer.start(metrics);
        try {
            return step.get();
        } finally {
            s.stop(metrics.timer(name));
        }
    }

    /** Without buckets there is no 99th percentile over all pods. */
    @Produces
    @Singleton
    static MeterFilter buckets() {
        return new MeterFilter() {
            @Override
            public DistributionStatisticConfig configure(Meter.Id id, DistributionStatisticConfig config) {
                if (id.getType() != Meter.Type.TIMER || !(id.getName().equals("http.server.requests") || id.getName().startsWith("difme_"))) return config;
                return DistributionStatisticConfig.builder().serviceLevelObjectives(BOUNDS).build().merge(config);
            }
        };
    }
}
