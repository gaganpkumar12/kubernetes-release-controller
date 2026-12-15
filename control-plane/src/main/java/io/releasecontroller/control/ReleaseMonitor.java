package io.releasecontroller.control;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

import static io.releasecontroller.control.PolicyEvaluator.*;
import static io.releasecontroller.control.ReleaseModels.*;

@Component
class ReleaseMonitor {
    private final ReleaseLedger ledger;
    private final KubernetesObserver kubernetes;
    private final ProbeRunner probes;
    private final PrometheusEvidence prometheus;
    private final ControlConfig config;
    private final Clock clock;
    private final UUID owner = UUID.randomUUID();

    ReleaseMonitor(ReleaseLedger ledger, KubernetesObserver kubernetes, ProbeRunner probes,
                   PrometheusEvidence prometheus, ControlConfig config, Clock clock) {
        this.ledger = ledger;
        this.kubernetes = kubernetes;
        this.probes = probes;
        this.prometheus = prometheus;
        this.config = config;
        this.clock = clock;
    }

    @Scheduled(fixedDelay = 1000)
    void reconcile() {
        if (!config.kubernetes) {
            return;
        }
        if (!ledger.renewWatcher(config.environment, config.cell, owner)) {
            probes.clear();
            return;
        }
        var active = ledger.active(config.environment, config.cell);
        if (active.isEmpty()) {
            probes.clear();
        }
        for (Release release : active) {
            reconcile(release.intent());
        }
    }

    private void reconcile(Intent intent) {
        var current = kubernetes.scan(intent);
        Stage stage = current.map(KubernetesObserver.Snapshot::stage)
                .flatMap(observed -> ledger.observe(intent.releaseId(), observed)).orElse(null);
        probes.update(intent, stage);
        if (stage != null && stage.terminal() == null) {
            evaluate(intent, stage);
        }
        current.ifPresent(snapshot -> ledger.runtime(intent.releaseId(), snapshot.runtime()));
    }

    private void evaluate(Intent intent, Stage stage) {
        if (stage.verifiedSince() == null) {
            ledger.evaluate(intent.releaseId(), stage.weight(), stage.binding().runUid(), null);
            return;
        }
        Instant now = clock.instant();
        Instant end = Instant.ofEpochSecond((now.getEpochSecond() - 7) / 30 * 30);
        Instant start = end.minus(WINDOW);
        if (start.isBefore(stage.verifiedSince()) || stage.previous() != null && stage.previous().windowEnd() != null
                && !end.isAfter(stage.previous().windowEnd())) {
            return;
        }

        var canaryProbes = probes.count(stage, start, end, "canary");
        var stableProbes = probes.count(stage, start, end, "stable");
        boolean orders = "orders".equals(intent.application());
        String canary = orders ? stage.binding().candidateDigest() : stage.binding().counterpartDigest();
        String stable = orders ? stage.binding().stableDigest() : stage.binding().counterpartDigest();
        Http canaryHttp = prometheus.sample(canary, end).orElse(null);
        boolean baseline = orders && stage.weight() == 100;
        Http stableHttp = baseline ? ledger.previousBaseline(intent.releaseId()).orElse(null)
                : stable.equals(canary) ? canaryHttp : prometheus.sample(stable, end).orElse(null);
        WindowEvidence evidence = new WindowEvidence(start, end, clock.instant(), stage.weight(), true,
                !config.probeToken.isBlank(), stableHttp, canaryHttp,
                canaryProbes, stableProbes, prometheus.checksum(canary, stable, baseline));
        ledger.evaluate(intent.releaseId(), stage.weight(), stage.binding().runUid(), evidence);
    }

}
