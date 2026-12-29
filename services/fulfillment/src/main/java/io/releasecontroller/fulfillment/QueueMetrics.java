package io.releasecontroller.fulfillment;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
final class QueueMetrics {
    private final JdbcTemplate jdbc;
    private volatile double pending = Double.NaN;

    QueueMetrics(JdbcTemplate jdbc, MeterRegistry metrics, @Value("${CELL_ID:local}") String cell) {
        this.jdbc = jdbc;
        Gauge.builder("fulfillment.live.pending", this, q -> q.pending).tag("cell", cell).register(metrics);
    }

    @Scheduled(fixedDelay = 10000, initialDelay = 10000)
    void refresh() {
        try {
            pending = jdbc.queryForObject("""
                    SELECT count(*) FROM orders.fulfillment_work
                    WHERE lane = 'live' AND status <> 'COMPLETED'
                    """, Long.class);
        } catch (RuntimeException error) {
            pending = Double.NaN;
            throw error;
        }
    }
}
