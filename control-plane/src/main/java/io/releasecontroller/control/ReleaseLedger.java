package io.releasecontroller.control;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static io.releasecontroller.control.PolicyEvaluator.*;
import static io.releasecontroller.control.ReleaseModels.*;

@Service
class ReleaseLedger {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final Clock clock;
    private final MeterRegistry metrics;
    private final ReleaseSignals signals;
    private final PolicyEvaluator evaluator = new PolicyEvaluator();

    ReleaseLedger(JdbcTemplate db, ObjectMapper json, Clock clock, MeterRegistry metrics) {
        this.db = db;
        this.json = json;
        this.clock = clock;
        this.metrics = metrics;
        this.signals = new ReleaseSignals(metrics);
    }

    @Transactional
    public Release create(Intent intent, String actor) {
        if (intent.candidateDigest().equals(intent.previousDigest()) || intent.schemaMin() > intent.schemaMax()
                || !intent.rollbackDigest().equals(intent.previousDigest())
                || intent.gitopsSha().equals(intent.previousGitopsSha())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Incompatible release metadata");
        }
        // Serialize intent creation even when no release currently owns the cell.
        db.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
                intent.environment() + "/" + intent.cellId());
        Optional<Release> existing = find(intent.releaseId(), false);
        if (existing.isPresent()) {
            Release release = existing.get();
            if (release.intent().equals(intent) && release.actor().equals(actor)) {
                return release;
            }
            throw conflict("Release ID was already used");
        }
        boolean replay = Boolean.TRUE.equals(db.queryForObject("""
                SELECT exists(SELECT 1 FROM release_intent
                 WHERE environment=? AND cell_id=? AND application=? AND (
                   intent->>'gitopsSha'=? OR
                   (status IN ('ABORT_REQUESTED','RECOVERING','ROLLED_BACK','CONVERGED') AND intent->>'candidateDigest'=?)))
                """, Boolean.class, intent.environment(), intent.cellId(), intent.application(),
                intent.gitopsSha(), intent.candidateDigest()));
        if (replay) {
            throw conflict("GitOps commit or failed digest was already registered");
        }
        Instant now = clock.instant();
        try {
            db.update("""
                    INSERT INTO release_intent(release_id,environment,cell_id,application,actor,policy_version,
                                               intent,status,created_at,changed_at)
                    VALUES (?,?,?,?,?,?,?::jsonb,'REQUESTED',?,?)
                    """, intent.releaseId(), intent.environment(), intent.cellId(), intent.application(), actor,
                    intent.policyVersion(), write(intent), time(now), time(now));
        } catch (DuplicateKeyException ex) {
            throw conflict("Cell already has an active release");
        }
        artifact(intent, "candidate", intent.candidateDigest());
        artifact(intent, "previous", intent.previousDigest());
        artifact(intent, "rollback", intent.rollbackDigest());
        audit(intent.releaseId(), actor, "REQUESTED", intent, now);
        return get(intent.releaseId());
    }

    private void artifact(Intent intent, String role, String digest) {
        db.update("INSERT INTO release_artifact VALUES(?,?,?)", intent.releaseId(), role, digest);
    }

    Release get(UUID id) {
        return required(id, false);
    }

    boolean renewWatcher(String environment, String cell, UUID owner) {
        return db.update("""
                INSERT INTO watcher_lease VALUES (?,?,?,statement_timestamp()+interval '20 seconds')
                ON CONFLICT (environment,cell_id) DO UPDATE SET owner=excluded.owner,lease_until=excluded.lease_until
                WHERE watcher_lease.owner=excluded.owner OR watcher_lease.lease_until<=statement_timestamp()
                """, environment, cell, owner) == 1;
    }

    List<Release> active(String environment, String cell) {
        return db.query("SELECT * FROM release_intent WHERE active AND environment=? AND cell_id=? ORDER BY created_at",
                (row, n) -> release(row), environment, cell);
    }

    List<Audit> audit(UUID id, long after, int limit) {
        get(id);
        return db.query("""
                SELECT * FROM audit_event WHERE release_id=? AND event_id>? ORDER BY event_id LIMIT ?
                """, (row, n) -> new Audit(row.getLong("event_id"), instant(row, "occurred_at"),
                row.getString("actor"), row.getString("event_type"), read(row.getString("details"), JsonNode.class)),
                id, after, limit);
    }

    @Transactional
    public Optional<Stage> observe(UUID id, Observation observation) {
        Release release = required(id, true);
        Intent intent = release.intent();
        Binding binding = observation.binding();
        int weight = observation.weight();
        Instant now = observation.observedAt();
        if (!release.active() || !List.of(5, 25, 100).contains(weight)
                || !intent.gitopsSha().equals(observation.gitopsSha())
                || !intent.candidateDigest().equals(binding.candidateDigest())
                || !intent.previousDigest().equals(binding.stableDigest())
                || !List.of("REQUESTED", "SYNCED", "ANALYZING", "WAITING_FOR_SAMPLES").contains(release.status())) {
            return Optional.empty();
        }

        Optional<Stage> existing = stage(id, weight);
        if (existing.isEmpty()) {
            if (weight != 5 && stage(id, weight == 25 ? 5 : 25)
                    .filter(prior -> prior.binding().rolloutUid().equals(binding.rolloutUid()))
                    .filter(prior -> prior.binding().generation() == binding.generation())
                    .filter(prior -> prior.terminal() != null && prior.terminal().status() == Status.PASS).isEmpty()) {
                return Optional.empty();
            }
            if ("REQUESTED".equals(release.status())) {
                transition(id, "SYNCED", true, now);
                audit(id, "watcher", "SYNCED", Map.of("gitopsSha", observation.gitopsSha()), now);
            }
            db.update("""
                    INSERT INTO gate_stage(release_id,weight,binding,run_uid,rollout_uid,generation,
                                           started_at,observed_at,verified_since,unavailable_since)
                    VALUES(?,?,?::jsonb,?,?,?,?,?,?,?)
                    """, id, weight, write(binding), binding.runUid(), binding.rolloutUid(), binding.generation(),
                    time(now), time(now), observation.ready() ? time(now) : null, time(now));
            transition(id, "ANALYZING", true, now);
            audit(id, "watcher", "STAGE_STARTED", observation, now);
        } else {
            Stage previous = existing.get();
            if (now.isBefore(previous.observedAt()) || !previous.binding().equals(binding)) {
                return Optional.empty();
            }
            Instant verified = previous.verifiedSince();
            if (observation.ready() != (verified != null)) {
                db.update("""
                        UPDATE gate_stage SET observed_at=?, verified_since=?, unavailable_since=coalesce(unavailable_since,?),
                                              previous_decision=NULL
                        WHERE release_id=? AND weight=?
                        """, time(now), observation.ready() ? time(now) : null, time(now), id, weight);
                audit(id, "watcher", observation.ready() ? "TARGET_READY" : "TARGET_NOT_READY", observation, now);
            } else {
                db.update("UPDATE gate_stage SET observed_at=? WHERE release_id=? AND weight=?", time(now), id, weight);
            }
        }
        resource(id, binding.rolloutUid(), observation.resourceVersion(), now, observation);
        return stage(id, weight);
    }

    Optional<Stage> stage(UUID id, int weight) {
        return db.query("SELECT * FROM gate_stage WHERE release_id=? AND weight=?", (row, n) ->
                new Stage(id, weight, read(row.getString("binding"), Binding.class),
                        instant(row, "started_at"), instant(row, "observed_at"), instant(row, "verified_since"),
                        instant(row, "unavailable_since"), read(row.getString("previous_decision"), Decision.class),
                        read(row.getString("terminal_decision"), Decision.class)), id, weight).stream().findFirst();
    }

    @Transactional
    public Optional<Decision> evaluate(UUID id, int weight, String runUid, WindowEvidence window) {
        Release release = required(id, true);
        Stage stage = stage(id, weight).filter(value -> runUid.equals(value.binding().runUid())).orElse(null);
        if (stage == null) {
            return Optional.empty();
        }
        if (window != null) {
            Optional<Decision> duplicate = db.query("""
                    SELECT decision FROM evidence_window WHERE release_id=? AND weight=? AND generation=? AND window_end=?
                    """, (row, n) -> read(row.getString("decision"), Decision.class), id, weight,
                    stage.binding().generation(), time(window.end())).stream().findFirst();
            if (duplicate.isPresent()) {
                return duplicate;
            }
            if (stage.previous() != null && stage.previous().windowEnd() != null
                    && !window.end().isAfter(stage.previous().windowEnd())) {
                return Optional.empty();
            }
        }
        if (stage.terminal() != null || !release.active()
                || !List.of("ANALYZING", "WAITING_FOR_SAMPLES").contains(release.status())) {
            return Optional.empty();
        }
        Instant now = clock.instant();
        var context = new StageContext(weight, stage.verifiedSince(), stage.unavailableSince(), now,
                "benchmark-v1".equals(release.intent().policyVersion()), stage.previous());
        Decision result = metrics.timer("release.gate.evaluation").record(() -> evaluator.evaluate(context, window));
        if (window == null && result.status() == Status.WAIT && stage.unavailableSince() != null) {
            return Optional.of(result);
        }
        if (window != null) {
            db.update("""
                    INSERT INTO evidence_window VALUES(?,?,?,?,?,?,?::jsonb,?::jsonb)
                    """, id, weight, stage.binding().generation(), time(window.start()), time(window.end()),
                    time(now), write(window), write(result));
        }
        Instant unavailable = result.unavailable()
                ? (stage.unavailableSince() == null ? now : stage.unavailableSince()) : null;
        String terminal = result.status() == Status.WAIT ? null : write(result);
        db.update("""
                UPDATE gate_stage SET unavailable_since=?, previous_decision=?::jsonb, terminal_decision=?::jsonb
                WHERE release_id=? AND weight=?
                """, time(unavailable), write(result), terminal, id, weight);
        String next = switch (result.status()) {
            case FAIL -> "ABORT_REQUESTED";
            case PASS -> "ANALYZING";
            case WAIT -> result.unavailable() ? "WAITING_FOR_SAMPLES" : "ANALYZING";
        };
        transition(id, next, true, now);
        audit(id, "policy", result.status().name(), Map.of("stage", weight, "binding", stage.binding(),
                "policyVersion", release.intent().policyVersion(), "decision", result, "context", context,
                "evidence", window == null ? Map.of() : window), now);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                signals.record(release.intent().cellId(), release.intent().application(),
                        release.intent().environment(), result, window);
            }
        });
        return Optional.of(result);
    }

    Optional<Http> previousBaseline(UUID id) {
        return db.query("""
                SELECT evidence FROM evidence_window WHERE release_id=? AND weight=25
                 AND decision->>'status'='PASS' AND window_end>=? ORDER BY window_end DESC LIMIT 1
                """, (row, n) -> read(row.getString("evidence"), WindowEvidence.class),
                id, time(clock.instant().minusSeconds(7200))).stream().map(WindowEvidence::stable).findFirst();
    }

    @Transactional
    public void runtime(UUID id, RuntimeState runtime) {
        Release release = required(id, true);
        if (!release.active()) {
            return;
        }
        Intent intent = release.intent();
        Instant now = runtime.observedAt();
        if (now.isBefore(release.changedAt())) {
            return;
        }
        resource(id, runtime.rolloutUid(), runtime.resourceVersion(), now, runtime);
        String status = release.status();
        if (runtime.aborted() && List.of("REQUESTED", "SYNCED", "ANALYZING", "WAITING_FOR_SAMPLES").contains(status)) {
            status = "ABORT_REQUESTED";
            transition(id, status, true, now);
            audit(id, "watcher", "CONTROLLER_ABORT", runtime, now);
        }
        if (List.of("ABORT_REQUESTED", "RECOVERING", "ROLLED_BACK").contains(status)) {
            boolean rollback = runtime.stableTraffic() && runtime.stableReady()
                    && intent.rollbackDigest().equals(runtime.stableDigest());
            boolean converged = rollback && runtime.healthy() && release.expectedRevertSha() != null
                    && release.expectedRevertSha().equals(runtime.gitopsSha());
            String next = converged ? "CONVERGED" : rollback ? "ROLLED_BACK" : "RECOVERING";
            if (!next.equals(status)) {
                transition(id, next, !converged, now);
                audit(id, "watcher", next, runtime, now);
            }
        } else if (runtime.healthy() && runtime.stableTraffic() && runtime.stableReady()
                && intent.candidateDigest().equals(runtime.stableDigest())
                && intent.gitopsSha().equals(runtime.gitopsSha())
                && stage(id, 100).filter(s -> s.binding().rolloutUid().equals(runtime.rolloutUid()))
                        .filter(s -> s.terminal() != null && s.terminal().status() == Status.PASS).isPresent()) {
            transition(id, "STABLE", false, now);
            audit(id, "watcher", "STABLE", runtime, now);
        }
    }

    @Transactional
    public Release emergency(UUID id, String actor, String reason) {
        Release release = required(id, true);
        if (!release.active()) {
            throw conflict("Release no longer owns the target");
        }
        Instant now = clock.instant();
        if (!List.of("ABORT_REQUESTED", "RECOVERING", "ROLLED_BACK").contains(release.status())) {
            transition(id, "ABORT_REQUESTED", true, now);
        }
        audit(id, actor, "EMERGENCY_ABORT", Map.of("reason", reason, "gitConverged", false), now);
        return get(id);
    }

    @Transactional
    public Release convergence(UUID id, String actor, Convergence convergence) {
        Release release = required(id, true);
        if (!List.of("ABORT_REQUESTED", "RECOVERING", "ROLLED_BACK").contains(release.status())
                || release.intent().gitopsSha().equals(convergence.gitopsSha())) {
            throw conflict("A revert commit requires an aborted release");
        }
        db.update("UPDATE release_intent SET expected_revert_sha=? WHERE release_id=?", convergence.gitopsSha(), id);
        audit(id, actor, "GIT_REVERT_RECORDED", convergence, clock.instant());
        return get(id);
    }

    private void resource(UUID id, String uid, String version, Instant observed, Object snapshot) {
        db.update("INSERT INTO rollout_observation VALUES(?,?,?,?,?::jsonb) ON CONFLICT DO NOTHING",
                id, uid, version, time(observed), write(snapshot));
    }

    private Release required(UUID id, boolean lock) {
        return find(id, lock).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    private Optional<Release> find(UUID id, boolean lock) {
        return db.query("SELECT * FROM release_intent WHERE release_id=?" + (lock ? " FOR UPDATE" : ""),
                (row, n) -> release(row), id).stream().findFirst();
    }

    private Release release(ResultSet row) throws SQLException {
        return new Release(read(row.getString("intent"), Intent.class), row.getString("actor"),
                row.getString("status"), row.getBoolean("active"), row.getString("expected_revert_sha"),
                instant(row, "created_at"), instant(row, "changed_at"));
    }

    private void transition(UUID id, String next, boolean active, Instant now) {
        db.update("UPDATE release_intent SET status=?,active=?,changed_at=? WHERE release_id=? AND (status<>? OR active<>?)",
                next, active, time(now), id, next, active);
    }

    private void audit(UUID id, String actor, String event, Object details, Instant at) {
        db.update("INSERT INTO audit_event(release_id,occurred_at,actor,event_type,details) VALUES(?,?,?,?,?::jsonb)",
                id, time(at), actor, event, write(details));
    }

    static OffsetDateTime time(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    static Instant instant(ResultSet row, String field) throws SQLException {
        OffsetDateTime value = row.getObject(field, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Cannot serialize release state", ex);
        }
    }

    private <T> T read(String value, Class<T> type) {
        if (value == null) {
            return null;
        }
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Cannot read release state", ex);
        }
    }

    private ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
