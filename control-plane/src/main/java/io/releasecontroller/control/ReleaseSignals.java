package io.releasecontroller.control;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import static io.releasecontroller.control.PolicyEvaluator.*;

/** Latest committed window per cohort. No order IDs, revision digests or release IDs in metric labels. */
final class ReleaseSignals {
    private final MeterRegistry metrics;
    private final ConcurrentHashMap<Tags, AtomicReference<Sample>> latest = new ConcurrentHashMap<>();
    private record Sample(long end, double attempts, double completed) {}

    ReleaseSignals(MeterRegistry metrics) {
        this.metrics = metrics;
    }

    void record(String cell, String app, String environment, Decision result, WindowEvidence window) {
        Tags tags = Tags.of("cell", cell, "application", app, "environment", environment);
        metrics.counter("release.gate.decisions", tags.and("state", result.status().name())).increment();
        if (window == null || !window.ready() || !window.probeTelemetry()
                || result.reasons().contains("STALE_EVIDENCE") || result.reasons().contains("TARGET_NOT_READY")) {
            return;
        }
        observe(tags.and("cohort", "canary"), window.end().getEpochSecond(), window.canaryBusiness());
        observe(tags.and("cohort", "stable"), window.end().getEpochSecond(), window.stableBusiness());
    }

    private void observe(Tags tags, long end, Business business) {
        if (business == null || !business.valid()) return;
        Sample value = new Sample(end, business.attempted(), business.completedByDeadline());
        var ref = latest.computeIfAbsent(tags, key -> {
            var state = new AtomicReference<>(value);
            Gauge.builder("release.probe.window.end.seconds", state, r -> r.get().end()).tags(key).register(metrics);
            Gauge.builder("release.probe.window.attempts", state, r -> r.get().attempts()).tags(key).register(metrics);
            Gauge.builder("release.probe.window.completed", state, r -> r.get().completed()).tags(key).register(metrics);
            return state;
        });
        ref.updateAndGet(old -> old.end() < end ? value : old);
    }
}
