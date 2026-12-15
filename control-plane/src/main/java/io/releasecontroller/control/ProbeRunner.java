package io.releasecontroller.control;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

import static io.releasecontroller.control.PolicyEvaluator.Business;
import static io.releasecontroller.control.ReleaseLedger.instant;
import static io.releasecontroller.control.ReleaseLedger.time;
import static io.releasecontroller.control.ReleaseModels.Intent;
import static io.releasecontroller.control.ReleaseModels.Stage;

@Component
class ProbeRunner {
    private final JdbcTemplate db;
    private final JsonHttp http;
    private final ReleaseLedger ledger;
    private final ControlConfig config;
    private final Clock clock;
    private final ExecutorService io = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore capacity = new Semaphore(96);
    private final ConcurrentHashMap<String, Active> active = new ConcurrentHashMap<>();
    private final java.util.Set<String> checking = ConcurrentHashMap.newKeySet();

    ProbeRunner(JdbcTemplate db, JsonHttp http, ReleaseLedger ledger, ControlConfig config, Clock clock) {
        this.db = db;
        this.http = http;
        this.ledger = ledger;
        this.config = config;
        this.clock = clock;
    }

    void clear() {
        active.clear();
    }

    void update(Intent intent, Stage stage) {
        String target = intent.application();
        if (stage == null || stage.verifiedSince() == null || stage.terminal() != null) {
            active.remove(target);
            return;
        }
        active.put(target, new Active(intent, stage));
    }

    @Scheduled(fixedRateString = "${PROBE_INTERVAL_MS:200}")
    void dispatch() {
        if (config.probeToken.isBlank()) {
            return;
        }
        Instant now = clock.instant();
        Instant slot = Instant.ofEpochMilli(now.toEpochMilli() / config.probeIntervalMillis * config.probeIntervalMillis);
        for (Active current : active.values()) {
            if (current.stage.observedAt().plusSeconds(12).isBefore(now)) {
                continue;
            }
            for (String cohort : List.of("stable", "canary")) {
                if (!capacity.tryAcquire()) {
                    continue;
                }
                io.submit(() -> {
                    try {
                        attempt(current, cohort, slot, now);
                    } finally {
                        capacity.release();
                    }
                });
            }
        }
    }

    private void attempt(Active current, String cohort, Instant slot, Instant now) {
        Intent intent = current.intent;
        Stage stage = current.stage;
        String id = "probe-" + UUID.randomUUID();
        int inserted = db.update("""
                INSERT INTO probe_attempt(release_id,weight,run_uid,cohort,slot,order_id,attempted_at,deadline)
                SELECT release_id,weight,run_uid,?,?,?,?,? FROM gate_stage
                WHERE release_id=? AND weight=? AND run_uid=? AND verified_since IS NOT NULL
                  AND terminal_decision IS NULL AND observed_at>=?
                ON CONFLICT DO NOTHING
                """, cohort, time(slot), id, time(now), time(now.plusSeconds(15)),
                stage.releaseId(), stage.weight(), stage.binding().runUid(), time(now.minusSeconds(12)));
        if (inserted == 0) {
            return;
        }
        boolean candidate = "canary".equals(cohort);
        String body = ledger.write(Map.of("order_id", id, "contract_version", 1, "items", List.of(Map.of("sku", "synthetic", "quantity", 1))));
        String url = candidate ? stage.binding().canaryOrdersUrl() : stage.binding().stableOrdersUrl();
        String worker = "fulfillment".equals(intent.application())
                ? (candidate ? intent.candidateDigest() : intent.previousDigest()) : stage.binding().counterpartDigest();
        var request = http.request(URI.create(url + "/internal/probes/orders"))
                .header("X-Probe-Token", config.probeToken).header("X-Worker-Revision", worker)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
        var response = http.send(request);
        db.update("UPDATE probe_attempt SET dispatched=true, observed=?::jsonb WHERE order_id=?",
                ledger.write(Map.of("postStatus", response.status())), id);
    }

    @Scheduled(fixedDelay = 500)
    void mature() {
        if (config.probeToken.isBlank()) {
            return;
        }
        List<Pending> matured = db.query("""
                SELECT p.*, i.application FROM probe_attempt p JOIN release_intent i USING (release_id)
                WHERE p.result IS NULL AND p.deadline<=? ORDER BY p.deadline LIMIT 96
                """, (row, n) -> new Pending(row.getObject("release_id", UUID.class), row.getInt("weight"),
                row.getString("application"), row.getString("cohort"), row.getString("order_id"),
                row.getBoolean("dispatched"), instant(row, "deadline")), time(clock.instant()));
        for (Pending pending : matured) {
            if (!checking.add(pending.orderId())) {
                continue;
            }
            if (!capacity.tryAcquire()) {
                checking.remove(pending.orderId());
                break;
            }
            io.submit(() -> {
                try {
                    finish(pending);
                } finally {
                    checking.remove(pending.orderId());
                    capacity.release();
                }
            });
        }
    }

    private void finish(Pending pending) {
        var binding = ledger.stage(pending.releaseId(), pending.weight()).orElseThrow().binding();
        boolean canary = "canary".equals(pending.cohort());
        boolean inOrders = "orders".equals(pending.application());
        String ordersRevision = inOrders
                ? (canary ? binding.candidateDigest() : binding.stableDigest()) : binding.counterpartDigest();
        String workerRevision = inOrders
                ? binding.counterpartDigest() : (canary ? binding.candidateDigest() : binding.stableDigest());
        // The status API sees the same durable cell database on either order revision.
        var request = http.request(URI.create(binding.stableOrdersUrl() + "/internal/probes/orders/" + pending.orderId()))
                .header("X-Probe-Token", config.probeToken).GET().build();
        var reply = pending.dispatched() ? http.send(request) : new JsonHttp.Reply(0, null);
        String outcome = classify(reply, ordersRevision, workerRevision, pending.deadline());
        db.update("""
                UPDATE probe_attempt SET result=?,observed=coalesce(observed,'{}'::jsonb)||?::jsonb
                WHERE order_id=? AND result IS NULL
                """, outcome, ledger.write(Map.of("statusCode", reply.status(), "actual",
                        reply.body() == null ? Map.of() : reply.body(), "expectedOrdersRevision", ordersRevision,
                        "expectedWorkerRevision", workerRevision)), pending.orderId());
    }

    static String classify(JsonHttp.Reply reply, String ordersRevision, String workerRevision, Instant deadline) {
        if (reply.status() == 404) {
            return "TIMED_OUT";
        }
        JsonNode evidence = reply.body();
        if (reply.status() != 200 || evidence == null || !evidence.hasNonNull("acceptance_revision")) {
            return "UNAVAILABLE";
        }
        String status = evidence.path("status").asText();
        if (!"ACCEPTED".equals(status) && !"COMPLETED".equals(status)) {
            return "UNAVAILABLE";
        }
        if (!ordersRevision.equals(evidence.path("acceptance_revision").asText())) {
            return "WRONG_REVISION";
        }
        if (!"COMPLETED".equals(status)) {
            return "TIMED_OUT";
        }
        if (!evidence.hasNonNull("worker_revision")) {
            return "UNAVAILABLE";
        }
        if (!workerRevision.equals(evidence.path("worker_revision").asText())) {
            return "WRONG_REVISION";
        }
        try {
            return Instant.parse(evidence.path("completed_at").asText()).isAfter(deadline) ? "TIMED_OUT" : "COMPLETED";
        } catch (java.time.format.DateTimeParseException ex) {
            return "UNAVAILABLE";
        }
    }

    Business count(Stage stage, Instant start, Instant end, String cohort) {
        return db.queryForObject("""
                SELECT count(*) AS attempts,
                       count(*) FILTER (WHERE result='COMPLETED') AS completed,
                       count(*) FILTER (WHERE result='WRONG_REVISION') AS wrong,
                       count(*) FILTER (WHERE result IS NULL OR result='UNAVAILABLE') AS unknown
                FROM probe_attempt
                WHERE release_id=? AND weight=? AND run_uid=? AND cohort=?
                  AND attempted_at>=? AND deadline>? AND deadline<=?
                """, (row, n) -> new Business(row.getLong("attempts"), row.getLong("completed"),
                row.getLong("wrong"), row.getLong("unknown")),
                stage.releaseId(), stage.weight(), stage.binding().runUid(), cohort,
                time(stage.verifiedSince()), time(start), time(end));
    }

    @PreDestroy void close() {
        io.shutdownNow();
    }

    private record Active(Intent intent, Stage stage) {}
    private record Pending(UUID releaseId, int weight, String application, String cohort,
                           String orderId, boolean dispatched, Instant deadline) {}
}
