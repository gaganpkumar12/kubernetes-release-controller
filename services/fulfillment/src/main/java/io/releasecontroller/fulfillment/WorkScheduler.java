package io.releasecontroller.fulfillment;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class WorkScheduler {
    private static final Logger LOG = LoggerFactory.getLogger(WorkScheduler.class);

    private final FulfillmentWorker worker;
    private final MeterRegistry metrics;
    private final String revision;
    private final String cell;
    private final boolean enabled;
    private final int liveBatch;
    private final int probeBatch;
    private final Duration lease;
    private final String owner = UUID.randomUUID().toString();

    WorkScheduler(FulfillmentWorker worker, MeterRegistry metrics,
                  @Value("${APP_REVISION:local-fulfillment}") String revision,
                  @Value("${CELL_ID:local}") String cell,
                  @Value("${WORKER_ENABLED:true}") boolean enabled,
                  @Value("${WORKER_LIVE_BATCH:100}") int liveBatch,
                  @Value("${WORKER_PROBE_BATCH:25}") int probeBatch,
                  @Value("${WORKER_LEASE_MS:10000}") long leaseMs) {
        if (liveBatch < 1 || probeBatch < 1 || leaseMs < 1000) {
            throw new IllegalArgumentException("Worker batch limits must be positive and leases at least one second");
        }
        this.worker = worker;
        this.metrics = metrics;
        this.revision = revision;
        this.cell = cell;
        this.enabled = enabled;
        this.liveBatch = liveBatch;
        this.probeBatch = probeBatch;
        this.lease = Duration.ofMillis(leaseMs);
    }

    @Scheduled(fixedDelayString = "${WORKER_POLL_MS:100}")
    void live() {
        process(liveBatch, false);
    }

    @Scheduled(fixedDelayString = "${WORKER_PROBE_POLL_MS:100}")
    void probes() {
        process(probeBatch, true);
    }

    private void process(int limit, boolean probe) {
        if (!enabled) {
            return;
        }
        String lane = probe ? "probe" : "live";
        var batch = metrics.timer("fulfillment.claim.duration", "cell", cell, "revision", revision, "lane", lane)
                .record(() -> worker.claimBatch(limit, owner, lease, probe));
        metrics.counter("fulfillment.claimed", "cell", cell, "revision", revision, "lane", lane)
                .increment(batch.size());
        try {
            worker.completeBatch(batch, owner).forEach(this::recordCompletion);
            return;
        } catch (RuntimeException error) {
            LOG.warn("Batch completion failed for {} claims. Retrying each claim separately.", batch.size(), error);
        }
        for (FulfillmentWorker.Claim claim : batch) {
            try {
                worker.complete(claim.workId(), claim.generation(), owner).ifPresent(this::recordCompletion);
            } catch (RuntimeException error) {
                LOG.warn("Completion failed for work {} generation {}. The lease can expire for retry.",
                        claim.workId(), claim.generation(), error);
            }
        }
    }

    private void recordCompletion(FulfillmentWorker.Completion completion) {
        metrics.counter("fulfillment.completed", "cell", cell, "revision", revision,
                "acceptance_revision", completion.acceptanceRevision(), "lane", completion.lane()).increment();
    }
}
