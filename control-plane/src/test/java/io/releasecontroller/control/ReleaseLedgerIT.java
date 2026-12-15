package io.releasecontroller.control;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static io.releasecontroller.control.PolicyEvaluator.*;
import static io.releasecontroller.control.ReleaseModels.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "RELEASE_TOKEN=test-ci", "GATE_TOKEN=test-gate", "OBSERVER_TOKEN=test-observer",
        "OPERATOR_TOKEN=test-operator", "LOCAL_OBSERVER_ENABLED=true", "KUBERNETES_ENABLED=false"
})
@EnabledIfEnvironmentVariable(named = "CONTROL_DB_URL", matches = "jdbc:postgresql:.*")
class ReleaseLedgerIT {
    private static final Instant START = Instant.parse("2026-01-01T12:00:00Z");
    private static final String BEFORE = "sha256:" + "a".repeat(64);
    private static final String CANDIDATE = "sha256:" + "b".repeat(64);
    private static final String GIT = "b".repeat(40);
    @Autowired ReleaseLedger ledger;
    @Autowired JdbcTemplate db;
    @Autowired TestRestTemplate http;
    @Autowired MutableClock clock;

    @Test void sameWindowCannotCountAsThreePassingWindowsAcrossRacingWatchersAndReplay() throws Exception {
        var intent = newIntent("cell-" + UUID.randomUUID().toString().substring(0, 8));
        clock.now = START;
        ledger.create(intent, "test");
        var binding = binding("run-" + intent.releaseId(), 4);
        var obs = new Observation(5, binding, "100", GIT, START, true);
        ledger.observe(intent.releaseId(), obs).orElseThrow();
        clock.now = START.plusSeconds(32);
        WindowEvidence first = evidence(1, 150, 150, true);
        var work = new ArrayList<Callable<Decision>>();
        for (int i = 0; i < 8; i++) {
            work.add(() -> ledger.evaluate(intent.releaseId(), 5, binding.runUid(), first).orElseThrow());
        }
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (var result : pool.invokeAll(work)) {
                assertThat(result.get().passStreak()).isEqualTo(1);
            }
        }
        assertThat(ledger.observe(intent.releaseId(), new Observation(5,
                binding("stale", 3), "99", GIT, START.plusSeconds(32), true))).isEmpty();
        assertThat(ledger.evaluate(intent.releaseId(), 5, "stale", first)).isEmpty();
        assertThat(ledger.stage(intent.releaseId(), 5).orElseThrow().terminal()).isNull();
        assertThat(ledger.audit(intent.releaseId(), 0, 100).stream()
                .filter(x -> x.eventType().equals("WAIT")).count()).isEqualTo(1);

        // The store contains all required state, including the prior window and stage ownership.
        for (int n : List.of(2, 3)) {
            clock.now = START.plusSeconds(n * 30L + 2);
            ledger.observe(intent.releaseId(), new Observation(5, binding, "10" + n, GIT, clock.now, true));
            assertThat(ledger.evaluate(intent.releaseId(), 5, binding.runUid(), evidence(n, 150, 150, true))
                    .orElseThrow().passStreak()).isEqualTo(n);
        }
        assertThat(ledger.stage(intent.releaseId(), 5).orElseThrow().terminal().status()).isEqualTo(Status.PASS);
        assertThat(ledger.evaluate(intent.releaseId(), 5, binding.runUid(), first).orElseThrow().passStreak()).isEqualTo(1);
        assertThat(ledger.evaluate(intent.releaseId(), 5, binding.runUid(), evidence(4, 150, 150, true))).isEmpty();
    }

    @Test void enoughHttpButBrokenCompletionAbortsAndGitSyncConvergesOnlyToStableDigest() {
        var intent = newIntent("cell-" + UUID.randomUUID().toString().substring(0, 8));
        clock.now = START;
        ledger.create(intent, "test");
        var binding = binding("run-" + intent.releaseId(), 7);
        ledger.observe(intent.releaseId(), new Observation(5, binding, "100", GIT, START, true));
        clock.now = START.plusSeconds(32);
        var result = ledger.evaluate(intent.releaseId(), 5, binding.runUid(), evidence(1, 8, 140, true)).orElseThrow();
        assertThat(result.reasons()).containsExactly("BUSINESS_COMPLETION_BREACH");
        assertThat(ledger.get(intent.releaseId()).status()).isEqualTo("ABORT_REQUESTED");

        clock.now = START.plusSeconds(45);
        ledger.runtime(intent.releaseId(), new RuntimeState("rollout", "101", GIT, BEFORE, true, true, false, true, clock.now));
        assertThat(ledger.get(intent.releaseId()).status()).isEqualTo("ROLLED_BACK");
        String reverted = "c".repeat(40);
        ledger.convergence(intent.releaseId(), "operator", new Convergence(reverted, "Reverted faulty image"));
        ledger.runtime(intent.releaseId(), new RuntimeState("rollout", "102", reverted, CANDIDATE, true, true, true, false, clock.now));
        assertThat(ledger.get(intent.releaseId()).active()).isTrue();
        ledger.runtime(intent.releaseId(), new RuntimeState("rollout", "103", reverted, BEFORE, true, true, true, false, clock.now));
        assertThat(ledger.get(intent.releaseId()).status()).isEqualTo("CONVERGED");
        assertThat(ledger.get(intent.releaseId()).active()).isFalse();

        assertThatThrownBy(() -> db.update("DELETE FROM audit_event WHERE release_id=?", intent.releaseId()))
                .isInstanceOf(DataAccessException.class);
        Intent replay = new Intent(UUID.randomUUID(), intent.environment(), intent.cellId(), intent.application(),
                CANDIDATE, BEFORE, BEFORE, "d".repeat(40), "c".repeat(40), 1, 2, "standard-v1", "replay");
        assertThatThrownBy(() -> ledger.create(replay, "test")).isInstanceOf(ResponseStatusException.class);
    }

    @Test void targetReadinessLossBreaksPassingSequenceAndMissingWindowTimesOut() {
        var intent = newIntent("cell-" + UUID.randomUUID().toString().substring(0, 8));
        clock.now = START;
        ledger.create(intent, "test");
        var binding = binding("run-" + intent.releaseId(), 4);
        ledger.observe(intent.releaseId(), new Observation(5, binding, "100", GIT, clock.now, true));
        clock.now = START.plusSeconds(32);
        ledger.evaluate(intent.releaseId(), 5, binding.runUid(), evidence(1, 150, 150, true)).orElseThrow();
        ledger.observe(intent.releaseId(), new Observation(5, binding, "101", GIT, clock.now, false));
        clock.now = START.plusSeconds(631);
        assertThat(ledger.evaluate(intent.releaseId(), 5, binding.runUid(), null).orElseThrow().status())
                .isEqualTo(Status.WAIT);
        clock.now = START.plusSeconds(632);
        assertThat(ledger.evaluate(intent.releaseId(), 5, binding.runUid(), null).orElseThrow().reasons())
                .contains("TARGET_NOT_READY", "TELEMETRY_TIMEOUT");
    }

    @Test void stableRequiresThreeOrderedStagePassesAndObservedFinalRouting() {
        Intent intent = newIntent("cell-" + UUID.randomUUID().toString().substring(0, 8));
        var stableHttp = new Http(2000, 0, 160, Map.of());
        var canaryHttp = new Http(620, 1, 180, Map.of());
        var business = new Business(150, 149, 0);
        clock.now = START;
        ledger.create(intent, "test");
        assertThat(ledger.observe(intent.releaseId(), new Observation(25, binding("run-25", 10),
                "too-early", GIT, clock.now, true))).isEmpty();

        for (int stage : List.of(5, 25, 100)) {
            Instant start = clock.instant();
            var current = binding("run-" + stage, 10);
            ledger.observe(intent.releaseId(), new Observation(stage, current,
                    "stage-" + stage, GIT, start, true)).orElseThrow();
            Http baseline = stage == 100 ? ledger.previousBaseline(intent.releaseId()).orElseThrow() : stableHttp;
            assertThat(baseline).isEqualTo(stableHttp);
            if (stage != 5) {
                String oldRun = stage == 25 ? "run-5" : "run-25";
                String uri = "/internal/releases/" + intent.releaseId() + "/stages/" + stage + "/decision?runUid=" + oldRun;
                var replay = http.exchange(uri, HttpMethod.GET, auth("test-gate", null), JsonNode.class);
                assertThat(replay.getBody().path("reasons").get(0).asText()).isEqualTo("STALE_ANALYSIS_RUN");
            }
            for (int n = 1; n <= 3; n++) {
                Instant end = start.plusSeconds(n * 30L);
                clock.now = end.plusSeconds(2);
                var window = new WindowEvidence(end.minusSeconds(30), end, end.plusSeconds(1),
                        stage, true, true, baseline, canaryHttp, business, business, "test");
                Decision decision = ledger.evaluate(intent.releaseId(), stage, current.runUid(), window).orElseThrow();
                assertThat(decision.status()).isEqualTo(n == 3 ? Status.PASS : Status.WAIT);
            }
        }

        ledger.runtime(intent.releaseId(), new RuntimeState("rollout", "before-switch", GIT,
                BEFORE, true, true, true, false, clock.now));
        assertThat(ledger.get(intent.releaseId()).status()).isEqualTo("ANALYZING");
        ledger.runtime(intent.releaseId(), new RuntimeState("rollout", "after-switch", GIT,
                CANDIDATE, true, true, true, false, clock.now));
        var release = ledger.get(intent.releaseId());
        assertThat(release.status()).isEqualTo("STABLE");
        assertThat(release.active()).isFalse();
        assertThat(ledger.audit(intent.releaseId(), 0, 100).stream().filter(event -> event.eventType().equals("PASS"))
                .map(event -> ((JsonNode) event.details()).path("stage").asInt()).toList()).containsExactly(5, 25, 100);
    }

    @Test void scopedHttpApiReadsOnlyAndRejectsStaleJob() {
        clock.now = START;
        Intent intent = newIntent("cell-1");
        assertThat(http.postForEntity("/v1/releases", intent, JsonNode.class).getStatusCode().value()).isEqualTo(401);
        assertThat(http.postForEntity("/v1/releases", auth("test-ci", intent), JsonNode.class).getStatusCode().value()).isEqualTo(200);
        assertThat(http.postForEntity("/v1/releases", auth("test-ci", intent), JsonNode.class).getStatusCode().value()).isEqualTo(200);
        var binding = binding("live-" + intent.releaseId(), 9);
        String base = "/internal/fixture/releases/" + intent.releaseId();
        assertThat(http.postForEntity(base + "/observations",
                auth("test-observer", new Observation(5, binding, "1", GIT, START, true)), JsonNode.class)
                .getStatusCode().value()).isEqualTo(200);
        clock.now = START.plusSeconds(32);
        assertThat(http.postForEntity(base + "/stages/5/windows?runUid=" + binding.runUid(),
                auth("test-observer", evidence(1, 94, 100, false)), JsonNode.class).getStatusCode().value()).isEqualTo(200);
        String decisionUrl = "/internal/releases/" + intent.releaseId() + "/stages/5/decision?runUid=";
        var stale = http.exchange(decisionUrl + "old", HttpMethod.GET, auth("test-gate", null), JsonNode.class);
        assertThat(stale.getBody().path("status").asText()).isEqualTo("WAIT");
        var fail = http.exchange(decisionUrl + binding.runUid(), HttpMethod.GET, auth("test-gate", null), JsonNode.class);
        assertThat(fail.getBody().path("status").asText()).isEqualTo("FAIL");
        assertThat(http.postForEntity("/v1/releases/" + intent.releaseId() + "/emergency",
                auth("test-gate", new Reason("drill")), JsonNode.class).getStatusCode().value()).isEqualTo(401);
    }

    private static <T> HttpEntity<T> auth(String token, T body) {
        var headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return new HttpEntity<>(body, headers);
    }

    private Intent newIntent(String cell) {
        return new Intent(UUID.randomUUID(), "local", cell, "orders", CANDIDATE, BEFORE, BEFORE,
                GIT, "a".repeat(40), 1, 2, "standard-v1", UUID.randomUUID().toString());
    }

    private Binding binding(String runUid, long generation) {
        return new Binding("local", "rollout", generation, runUid, runUid, "prev", "next",
                BEFORE, CANDIDATE, BEFORE, "http://localhost:8081", "http://localhost:8082");
    }

    private WindowEvidence evidence(int window, int completed, int attempts, boolean httpPresent) {
        Instant end = START.plusSeconds(window * 30L);
        return new WindowEvidence(end.minusSeconds(30), end, end.plusSeconds(1), 5, true, true,
                new Http(5000, 0, 160, Map.of()), httpPresent ? new Http(620, 1, 180, Map.of()) : null,
                new Business(attempts, completed, 0), new Business(150, 150, 0), "test");
    }

    @TestConfiguration
    static class ClockConfiguration {
        @Bean @Primary MutableClock manualClock() {
            return new MutableClock();
        }
    }

    static final class MutableClock extends Clock {
        volatile Instant now = START;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
