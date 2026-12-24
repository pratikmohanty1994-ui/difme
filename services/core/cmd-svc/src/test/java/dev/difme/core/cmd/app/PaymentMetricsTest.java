package dev.difme.core.cmd.app;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.difme.core.common.Uuid7;
import io.micrometer.prometheus.PrometheusConfig;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import java.time.Instant;
import java.util.Random;
import org.junit.jupiter.api.Test;

class PaymentMetricsTest {
    /** The names and labels the alerts use (deploy/platform/observability/dashboards/alerts.yaml), as they are scraped. */
    @Test
    void theScrapeHoldsWhatTheAlertsRead() {
        var registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        registry.config().meterFilter(PaymentMetrics.buckets());
        PaymentMetrics m = new PaymentMetrics();
        m.metrics = registry;
        Instant accepted = Instant.parse("2026-12-24T10:00:00Z");
        var id = Uuid7.of(accepted, new Random(1));
        m.ended(id, PaymentMetrics.End.COMPLETED, "bank-b", accepted.plusMillis(450));
        m.ended(id, PaymentMetrics.End.COMPENSATED, null, accepted.plusSeconds(9));
        m.timed("difme_ledger_write_seconds", () -> "ok");
        assertThrows(IllegalStateException.class, () -> m.timed("difme_ledger_write_seconds", () -> { throw new IllegalStateException(); }));
        registry.timer("http.server.requests", "outcome", "SUCCESS").record(java.time.Duration.ofMillis(300));
        String s = registry.scrape().replace(",}", "}");
        for (String line : new String[] {
                "difme_payments_ended_total{outcome=\"completed\",route=\"interbank\"} 1.0",
                "difme_payments_ended_total{outcome=\"compensated\",route=\"own\"} 1.0",
                "difme_settlement_lag_seconds_bucket{route=\"interbank\",le=\"0.4\"} 0.0",
                "difme_settlement_lag_seconds_bucket{route=\"interbank\",le=\"0.5\"} 1.0",
                "difme_ledger_write_seconds_count 2.0",
                "http_server_requests_seconds_bucket{outcome=\"SUCCESS\",le=\"0.4\"} 1.0"})
            assertTrue(s.contains(line), line + "\n" + s);
    }
}
