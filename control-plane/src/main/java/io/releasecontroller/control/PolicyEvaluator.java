package io.releasecontroller.control;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class PolicyEvaluator {
    public static final Duration WINDOW = Duration.ofSeconds(30);
    public static final Duration MISSING_LIMIT = Duration.ofMinutes(10);
    public static final Duration MAX_WINDOW_AGE = Duration.ofSeconds(30);

    public enum Status { WAIT, PASS, FAIL }

    public record Http(long attempts, long serverErrors, double p95Millis,
                       Map<String, Double> histogram, Double telemetryAgeSeconds) {
        public Http(long attempts, long serverErrors, double p95Millis, Map<String, Double> histogram) {
            this(attempts, serverErrors, p95Millis, histogram, null);
        }

        boolean valid() {
            return attempts > 0 && serverErrors >= 0 && serverErrors <= attempts
                    && Double.isFinite(p95Millis) && p95Millis >= 0;
        }

        double errorRate() {
            return (double) serverErrors / attempts;
        }
    }

    public record Business(long attempted, long completedByDeadline, long wrongRevision, long unavailable) {
        public Business(long attempted, long completedByDeadline, long wrongRevision) {
            this(attempted, completedByDeadline, wrongRevision, 0);
        }
        boolean valid() {
            return attempted > 0 && completedByDeadline >= 0 && wrongRevision >= 0 && unavailable == 0
                    && completedByDeadline <= attempted && wrongRevision <= attempted - completedByDeadline;
        }

        double completionRate() {
            return (double) completedByDeadline / attempted;
        }
    }

    public record WindowEvidence(Instant start, Instant end, Instant collectedAt, int observedWeight,
                                 boolean ready, boolean probeTelemetry, Http stable, Http canary,
                                 Business canaryBusiness, Business stableBusiness, String queryChecksum) {}

    public record StageContext(int weight, Instant verifiedSince, Instant unavailableSince,
                               Instant now, boolean benchmark, Decision previous) {}

    public record Decision(Status status, List<String> reasons, Instant windowEnd, int passStreak,
                           Map<String, Integer> breachStreaks, boolean unavailable) {}

    public Decision evaluate(StageContext stage, WindowEvidence window) {
        if (stage.verifiedSince == null) {
            return waiting(stage, window, "TARGET_NOT_READY");
        }
        if (window == null) {
            return waiting(stage, null, "MISSING_METRIC");
        }
        if (!window.ready || window.observedWeight != stage.weight || window.start.isBefore(stage.verifiedSince)) {
            return waiting(stage, window, "TARGET_NOT_READY");
        }
        if (!window.start.plus(WINDOW).equals(window.end) || window.end.isAfter(window.collectedAt)
                || window.collectedAt.isAfter(stage.now) || window.end.plus(MAX_WINDOW_AGE).isBefore(stage.now)) {
            return waiting(stage, window, "STALE_EVIDENCE");
        }

        boolean adjacent = stage.previous != null && stage.previous.windowEnd != null
                && stage.previous.windowEnd.equals(window.start);
        var reasons = new ArrayList<String>();
        var breaches = new LinkedHashMap<String, Integer>();
        Business canaryBusiness = window.canaryBusiness;
        Business stableBusiness = window.stableBusiness;
        boolean businessPresent = window.probeTelemetry && canaryBusiness != null && canaryBusiness.valid();
        boolean businessSampled = businessPresent && canaryBusiness.attempted >= 100;
        boolean stablePresent = window.probeTelemetry && stableBusiness != null && stableBusiness.valid();
        boolean stableSampled = stablePresent && stableBusiness.attempted >= 100;

        if (businessSampled && canaryBusiness.completionRate() < .95) {
            return new Decision(Status.FAIL, List.of("BUSINESS_COMPLETION_BREACH"), window.end, 0,
                    Map.of("BUSINESS_COMPLETION_BREACH", 1), false);
        }
        if (businessSampled && canaryBusiness.completionRate() < .99) {
            breach("BUSINESS_COMPLETION_BREACH", adjacent, stage, reasons, breaches);
        }

        boolean httpPresent = window.canary != null && window.canary.valid()
                && window.stable != null && window.stable.valid();
        boolean httpSampled = httpPresent && window.canary.attempts >= 500 && window.stable.attempts >= 500;
        if (httpSampled) {
            if (window.canary.errorRate() >= .005 || window.canary.errorRate() - window.stable.errorRate() > .003) {
                breach("HTTP_ERROR_BREACH", adjacent, stage, reasons, breaches);
            }
            if (window.canary.p95Millis > 250 || window.canary.p95Millis > 1.25 * window.stable.p95Millis) {
                breach("LATENCY_BREACH", adjacent, stage, reasons, breaches);
            }
        }
        if (breaches.values().stream().anyMatch(value -> value >= 2)) {
            return new Decision(Status.FAIL, List.copyOf(reasons), window.end, 0, Map.copyOf(breaches), false);
        }

        boolean unavailable = !httpSampled || !businessSampled || !stableSampled;
        if (!httpPresent || !businessPresent || !stablePresent) {
            reasons.add("MISSING_METRIC");
        }
        if ((httpPresent && !httpSampled) || (businessPresent && !businessSampled) || (stablePresent && !stableSampled)) {
            reasons.add("INSUFFICIENT_SAMPLES");
        }
        if (stableSampled && stableBusiness.completionRate() < .99
                || httpSampled && (window.stable.errorRate() >= .005 || window.stable.p95Millis > 250)) {
            reasons.add("STABLE_BASELINE_DEGRADED");
        }
        if (!reasons.isEmpty()) {
            return withTimeout(stage, window, reasons, 0, breaches, unavailable);
        }

        int streak = (adjacent ? stage.previous.passStreak : 0) + 1;
        int needed = stage.benchmark ? 180 : 3;
        return new Decision(streak >= needed ? Status.PASS : Status.WAIT,
                List.of(streak >= needed ? "POLICY_PASS" : "COLLECTING_PASSING_WINDOWS"), window.end,
                streak, Map.of(), false);
    }

    private void breach(String name, boolean adjacent, StageContext stage,
                        List<String> reasons, Map<String, Integer> breaches) {
        reasons.add(name);
        int previous = adjacent ? stage.previous.breachStreaks.getOrDefault(name, 0) : 0;
        breaches.put(name, previous + 1);
    }

    private Decision waiting(StageContext stage, WindowEvidence window, String reason) {
        return withTimeout(stage, window, List.of(reason), 0, Map.of(), true);
    }

    private Decision withTimeout(StageContext stage, WindowEvidence window, List<String> reasons, int passStreak,
                                 Map<String, Integer> breaches, boolean unavailable) {
        if (unavailable && stage.unavailableSince != null
                && !stage.now.isBefore(stage.unavailableSince.plus(MISSING_LIMIT))) {
            var timeout = new ArrayList<>(reasons);
            timeout.add("TELEMETRY_TIMEOUT");
            return new Decision(Status.FAIL, List.copyOf(timeout), window == null ? null : window.end, 0,
                    Map.copyOf(breaches), true);
        }
        return new Decision(Status.WAIT, List.copyOf(reasons), window == null ? null : window.end, passStreak,
                Map.copyOf(breaches), unavailable);
    }
}
