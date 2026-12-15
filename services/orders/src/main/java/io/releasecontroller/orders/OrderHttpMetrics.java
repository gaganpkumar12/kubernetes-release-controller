package io.releasecontroller.orders;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
public class OrderHttpMetrics extends OncePerRequestFilter {
    private final MeterRegistry registry;
    private final String revision;
    private final String cell;

    OrderHttpMetrics(MeterRegistry registry, @Value("${APP_REVISION:local-orders}") String revision,
                     @Value("${CELL_ID:local}") String cell) {
        this.registry = registry;
        this.revision = revision;
        this.cell = cell;
        // Pre-register 5xx counters so a clean cohort has zero errors, rather than a missing series.
        meter("200");
        meter("500");
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"POST".equals(request.getMethod()) || !"/orders".equals(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Timer.Sample timer = Timer.start(registry);
        try {
            chain.doFilter(request, response);
        } catch (ServletException | IOException | RuntimeException e) {
            timer.stop(meter("500"));
            throw e;
        }
        timer.stop(meter(Integer.toString(response.getStatus())));
    }

    private Timer meter(String status) {
        return Timer.builder("orders.http.request.duration")
                .serviceLevelObjectives(Duration.ofMillis(5), Duration.ofMillis(10), Duration.ofMillis(25),
                        Duration.ofMillis(50), Duration.ofMillis(100), Duration.ofMillis(125),
                        Duration.ofMillis(150), Duration.ofMillis(175), Duration.ofMillis(200),
                        Duration.ofMillis(225), Duration.ofMillis(250), Duration.ofMillis(300),
                        Duration.ofMillis(500), Duration.ofSeconds(1), Duration.ofSeconds(3))
                .tags("cell", cell, "revision", revision, "status", status, "route", "orders")
                .register(registry);
    }
}
