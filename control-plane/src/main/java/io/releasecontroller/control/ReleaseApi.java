package io.releasecontroller.control;

import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static io.releasecontroller.control.PolicyEvaluator.*;
import static io.releasecontroller.control.ReleaseModels.*;

@RestController
class ReleaseApi {
    private static final String AUTH = "Authorization";
    private final ReleaseLedger ledger;
    private final ControlConfig config;
    private final KubernetesObserver kubernetes;
    private final Clock clock;

    ReleaseApi(ReleaseLedger ledger, ControlConfig config, KubernetesObserver kubernetes, Clock clock) {
        this.ledger = ledger;
        this.config = config;
        this.kubernetes = kubernetes;
        this.clock = clock;
    }

    @PostMapping("/v1/releases")
    Release create(@RequestHeader(value = AUTH, required = false) String auth, @Valid @RequestBody Intent intent) {
        require(auth, "RELEASE");
        if (!config.environment.equals(intent.environment()) || !config.cell.equals(intent.cellId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return ledger.create(intent, config.releaseActor);
    }

    @GetMapping("/v1/releases/{id}")
    Release get(@RequestHeader(value = AUTH, required = false) String auth, @PathVariable UUID id) {
        require(auth, "RELEASE", "OPERATOR");
        return ledger.get(id);
    }

    @GetMapping("/v1/releases/{id}/audit")
    List<Audit> audit(@RequestHeader(value = AUTH, required = false) String auth, @PathVariable UUID id,
                      @RequestParam(defaultValue = "0") long after, @RequestParam(defaultValue = "500") int limit) {
        require(auth, "RELEASE", "OPERATOR");
        return ledger.audit(id, after, Math.max(1, Math.min(1000, limit)));
    }

    @PostMapping("/v1/releases/{id}/emergency")
    Release emergency(@RequestHeader(value = AUTH, required = false) String auth, @PathVariable UUID id,
                      @Valid @RequestBody Reason reason) {
        require(auth, "OPERATOR");
        return ledger.emergency(id, config.operatorActor, reason.reason());
    }

    @PostMapping("/v1/releases/{id}/git-convergence")
    Release convergence(@RequestHeader(value = AUTH, required = false) String auth, @PathVariable UUID id,
                        @Valid @RequestBody Convergence convergence) {
        require(auth, "OPERATOR");
        return ledger.convergence(id, config.operatorActor, convergence);
    }

    @GetMapping("/internal/releases/{id}/stages/{stage}/decision")
    Decision decision(@RequestHeader(value = AUTH, required = false) String auth,
                      @PathVariable UUID id, @PathVariable int stage,
                      @RequestParam(required = false) String namespace,
                      @RequestParam(required = false) String jobName,
                      @RequestParam(required = false) String runUid) {
        require(auth, "GATE");
        Release release = ledger.get(id);
        if (!release.active()) {
            return waitFor("STALE_ANALYSIS_RUN");
        }
        Optional<Stage> bound = ledger.stage(id, stage);
        if (bound.isEmpty()) {
            return waitFor("COLLECTING_EVIDENCE");
        }
        Stage current = bound.get();
        Optional<Boolean> live = config.observerEnabled
                ? Optional.of(true).filter(ignored -> current.binding().runUid().equals(runUid))
                : kubernetes.currentJob(release.intent(), current, jobName, namespace);
        if (live.isEmpty()) {
            return waitFor("STALE_ANALYSIS_RUN");
        }
        if (List.of("ABORT_REQUESTED", "RECOVERING", "ROLLED_BACK").contains(release.status())) {
            return current.terminal() != null && current.terminal().status() == Status.FAIL
                    ? current.terminal() : new Decision(Status.FAIL, List.of("RELEASE_ABORTED"), null, 0, Map.of(), false);
        }
        if (current.terminal() != null && current.terminal().status() == Status.PASS) {
            if (current.verifiedSince() == null
                    || current.verifiedSince().isAfter(current.terminal().windowEnd().minus(WINDOW))
                    || current.observedAt().plusSeconds(12).isBefore(clock.instant())
                    || !live.orElseThrow()
                    || current.terminal().windowEnd().plus(MAX_WINDOW_AGE).isBefore(clock.instant())) {
                return waitFor("STALE_EVIDENCE");
            }
            return current.terminal();
        }
        return current.previous() == null ? waitFor("COLLECTING_EVIDENCE") : current.previous();
    }

    @PostMapping("/internal/fixture/releases/{id}/observations")
    Stage fixtureObserve(@RequestHeader(value = AUTH, required = false) String auth, @PathVariable UUID id,
                         @RequestBody Observation observation) {
        fixture(auth);
        return ledger.observe(id, observation).orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT));
    }

    @PostMapping("/internal/fixture/releases/{id}/stages/{stage}/windows")
    Decision fixtureEvidence(@RequestHeader(value = AUTH, required = false) String auth, @PathVariable UUID id,
                             @PathVariable int stage, @RequestParam String runUid, @RequestBody WindowEvidence evidence) {
        fixture(auth);
        return ledger.evaluate(id, stage, runUid, evidence)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT));
    }

    @PostMapping("/internal/fixture/releases/{id}/runtime")
    Release fixtureRuntime(@RequestHeader(value = AUTH, required = false) String auth, @PathVariable UUID id,
                           @RequestBody RuntimeState runtime) {
        fixture(auth);
        ledger.runtime(id, runtime);
        return ledger.get(id);
    }

    private void fixture(String auth) {
        if (!config.observerEnabled) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        require(auth, "OBSERVER");
    }

    private Decision waitFor(String reason) {
        return new Decision(Status.WAIT, List.of(reason), null, 0, Map.of(), true);
    }

    private void require(String presented, String... roles) {
        if (presented != null && presented.startsWith("Bearer ")) {
            byte[] actual = presented.substring(7).getBytes(StandardCharsets.UTF_8);
            for (String role : roles) {
                String token = config.token(role);
                if (!token.isBlank() && MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8), actual)) {
                    return;
                }
            }
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }
}
