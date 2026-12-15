package io.releasecontroller.control;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import static io.releasecontroller.control.PolicyEvaluator.*;
import static io.releasecontroller.control.ReleaseModels.*;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@EnabledIfEnvironmentVariable(named = "BENCH_TARGETS", matches = "[1-9][0-9]*")
@EnabledIfEnvironmentVariable(named = "CONTROL_DB_URL", matches = "jdbc:postgresql:.*")
class ControlBenchIT {
    private static final String STABLE = "sha256:" + "a".repeat(64);
    private static final String CANARY = "sha256:" + "b".repeat(64);
    @Autowired ReleaseLedger ledger;
    @Autowired Clock clock;

    @Test void measureIntentIngestionAndCommittedWindowUnderParallelTargets() throws Exception {
        int targetCount = Integer.parseInt(System.getenv("BENCH_TARGETS"));
        String run = UUID.randomUUID().toString().substring(0, 8);
        var targets = IntStream.range(0, targetCount).mapToObj(index ->
                new Intent(UUID.randomUUID(), "lab", "cell-" + run + "-" + index, "orders", CANARY, STABLE,
                        STABLE, "b".repeat(40), "a".repeat(40), 1, 2, "standard-v1", run)).toList();
        try (var pool = Executors.newFixedThreadPool(8)) {
            long start = System.nanoTime();
            var create = new ArrayList<Callable<Long>>();
            for (Intent intent : targets) {
                create.add(() -> {
                    long at = System.nanoTime();
                    ledger.create(intent, "benchmark-ci");
                    return System.nanoTime() - at;
                });
            }
            double ingestMillis = p95(pool.invokeAll(create));
            double ingestSeconds = (System.nanoTime() - start) / 1e9;
            Instant end = clock.instant().minusSeconds(1);
            Instant windowStart = end.minusSeconds(30);
            var window = new WindowEvidence(windowStart, end, end, 5, true, true, new Http(10000, 0, 160, Map.of()),
                    new Http(620, 1, 180, Map.of()), new Business(150, 150, 0), new Business(150, 150, 0), "bench-fixture");
            var evaluate = new ArrayList<Callable<Long>>();
            for (Intent intent : targets) {
                evaluate.add(() -> {
                    String uid = intent.releaseId().toString();
                    var binding = new Binding("lab", uid, 1, uid, uid, "stable", "canary", STABLE, CANARY, STABLE,
                            "http://localhost:8081", "http://localhost:8082");
                    long at = System.nanoTime();
                    ledger.observe(intent.releaseId(), new Observation(5, binding, "1", intent.gitopsSha(), windowStart, true))
                            .orElseThrow();
                    Decision result = ledger.evaluate(intent.releaseId(), 5, uid, window).orElseThrow();
                    assertThat(result.passStreak()).isEqualTo(1);
                    return System.nanoTime() - at;
                });
            }
            long evalStarted = System.nanoTime();
            double evalMillis = p95(pool.invokeAll(evaluate));
            double convergence = (System.nanoTime() - evalStarted) / 1e9;
            System.out.printf(java.util.Locale.ROOT,
                    "{\"targets\":%d,\"intents_per_min\":%.2f,\"intent_p95_ms\":%.2f,\"observe_and_evaluate_p95_ms\":%.2f,\"all_windows_committed_seconds\":%.3f}%n",
                    targetCount, targetCount * 60 / ingestSeconds, ingestMillis, evalMillis, convergence);
        }
    }

    private static double p95(java.util.List<Future<Long>> futures) throws Exception {
        var values = new long[futures.size()];
        for (int i = 0; i < values.length; i++) values[i] = futures.get(i).get();
        Arrays.sort(values);
        return values[(int) Math.ceil(values.length * .95) - 1] / 1e6;
    }
}
