package io.releasecontroller.fulfillment;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component("workSchema")
public class WorkSchemaHealth implements HealthIndicator {
    private final JdbcTemplate jdbc;
    private final boolean legacy;

    WorkSchemaHealth(JdbcTemplate jdbc, @Value("${SCHEMA_COMPAT:expanded}") String compatibility) {
        this.jdbc = jdbc;
        this.legacy = FulfillmentApplication.isLegacyBuild() || "legacy".equals(compatibility);
    }

    @Override
    public Health health() {
        try {
            jdbc.execute("SELECT work_id FROM orders.fulfillment_work LIMIT 0");
            jdbc.execute(legacy ? "SELECT work_id FROM fulfillment.artifact LIMIT 0"
                    : "SELECT shipping_method FROM fulfillment.artifact LIMIT 0");
            return Health.up().build();
        } catch (DataAccessException e) {
            return Health.down().build();
        }
    }
}
