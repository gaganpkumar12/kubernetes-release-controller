package io.releasecontroller.fulfillment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

@EnabledIfEnvironmentVariable(named = "DB_INTEGRATION_TEST", matches = "true")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"WORKER_ENABLED=false", "APP_REVISION=lease-fixture-worker", "SCHEMA_COMPAT=expanded"})
class FulfillmentWorkerIntegrationTest {
    private static final String REVISION = "lease-fixture-worker";
    private static final Duration LEASE = Duration.ofSeconds(15);

    @Autowired
    FulfillmentWorker worker;
    @Autowired
    JdbcTemplate jdbc;

    @Test
    void competingClaimsAndExpiredOwnerCannotComplete() throws Exception {
        Fixture fixture = enqueue("probe-expiring");
        var start = new CountDownLatch(1);
        List<FulfillmentWorker.Claim> first;
        List<FulfillmentWorker.Claim> second;
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> {
                start.await();
                return worker.claimBatch(10, "owner-a", LEASE, true);
            });
            var b = pool.submit(() -> {
                start.await();
                return worker.claimBatch(10, "owner-b", LEASE, true);
            });
            start.countDown();
            first = a.get(5, TimeUnit.SECONDS);
            second = b.get(5, TimeUnit.SECONDS);
        }

        assertThat(first.size() + second.size()).isOne();
        String oldOwner = first.isEmpty() ? "owner-b" : "owner-a";
        var old = first.isEmpty() ? second.getFirst() : first.getFirst();
        assertThat(old.workId()).isEqualTo(fixture.workId());
        assertThat(old.generation()).isOne();

        jdbc.update("UPDATE orders.fulfillment_work SET lease_until = clock_timestamp() WHERE work_id = ?",
                fixture.workId());
        assertThat(worker.complete(old.workId(), old.generation(), oldOwner)).isEmpty();
        var recovered = worker.claimBatch(1, "replacement-owner", LEASE, true).getFirst();
        assertThat(recovered.workId()).isEqualTo(old.workId());
        assertThat(recovered.generation()).isEqualTo(2);
        assertThat(worker.complete(old.workId(), old.generation(), oldOwner)).isEmpty();
        assertThat(worker.complete(recovered.workId(), recovered.generation(), "replacement-owner")).isPresent();
        assertThat(worker.complete(recovered.workId(), recovered.generation(), "replacement-owner")).isEmpty();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM fulfillment.artifact
                WHERE order_id = ? AND claim_generation = 2 AND revision = ?
                """, Integer.class, fixture.orderId(), REVISION)).isOne();
    }

    @Test
    void staleClaimDoesNotPreventValidBatchCompletion() {
        Fixture stale = enqueue("probe-stale");
        Fixture valid = enqueue("probe-valid");
        var claims = worker.claimBatch(2, "batch-owner", LEASE, true);
        var staleClaim = claims.stream().filter(claim -> claim.workId().equals(stale.workId())).findFirst().orElseThrow();
        jdbc.update("UPDATE orders.fulfillment_work SET lease_until = clock_timestamp() WHERE work_id = ?", stale.workId());

        assertThat(worker.completeBatch(claims, "batch-owner")).hasSize(1);
        assertThat(worker.completeBatch(claims, "batch-owner")).isEmpty();
        assertThat(jdbc.queryForList("SELECT order_id FROM fulfillment.artifact WHERE order_id IN (?, ?) ORDER BY order_id",
                String.class, stale.orderId(), valid.orderId())).containsExactly(valid.orderId());

        var replacement = worker.claimBatch(1, "reclaimed-owner", LEASE, true).getFirst();
        assertThat(replacement.workId()).isEqualTo(stale.workId());
        assertThat(replacement.generation()).isGreaterThan(staleClaim.generation());
        assertThat(worker.complete(replacement.workId(), replacement.generation(), "reclaimed-owner")).isPresent();
    }

    @Test
    void failedArtifactInsertRollsBackBatchAndAllowsIndependentRetry() {
        Fixture fixture = enqueue("probe-transaction");
        Fixture other = enqueue("probe-unaffected");
        var claims = worker.claimBatch(2, "tx-owner", LEASE, true);
        jdbc.update("""
                INSERT INTO fulfillment.artifact (order_id, work_id, claim_generation, revision, lane, completed_at)
                VALUES (?, ?, 0, ?, 'probe', clock_timestamp())
                """, fixture.orderId(), fixture.workId(), REVISION);

        assertThatThrownBy(() -> worker.completeBatch(claims, "tx-owner"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject("SELECT status FROM orders.fulfillment_work WHERE work_id = ?",
                String.class, fixture.workId())).isEqualTo("CLAIMED");
        assertThat(jdbc.queryForObject("SELECT status FROM orders.fulfillment_work WHERE work_id = ?",
                String.class, other.workId())).isEqualTo("CLAIMED");

        var good = claims.stream().filter(claim -> claim.workId().equals(other.workId())).findFirst().orElseThrow();
        assertThat(worker.complete(good.workId(), good.generation(), "tx-owner")).isPresent();
        var claim = claims.stream().filter(item -> item.workId().equals(fixture.workId())).findFirst().orElseThrow();
        jdbc.update("DELETE FROM fulfillment.artifact WHERE order_id = ?", fixture.orderId());
        assertThat(worker.complete(claim.workId(), claim.generation(), "tx-owner")).isPresent();
        assertThat(jdbc.queryForObject("SELECT status FROM orders.fulfillment_work WHERE work_id = ?",
                String.class, fixture.workId())).isEqualTo("COMPLETED");
    }

    private Fixture enqueue(String prefix) {
        String orderId = prefix + "-" + UUID.randomUUID();
        UUID workId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO orders.orders
                    (order_id, request_fingerprint, contract_version, items, acceptance_revision, lane,
                     expected_worker_revision)
                VALUES (?, repeat('f', 64), 1, '[]'::jsonb, 'fixture-orders', 'probe', ?)
                """, orderId, REVISION);
        jdbc.update("""
                INSERT INTO orders.fulfillment_work
                    (work_id, order_id, contract_version, lane, expected_worker_revision)
                VALUES (?, ?, 1, 'probe', ?)
                """, workId, orderId, REVISION);
        return new Fixture(orderId, workId);
    }

    private record Fixture(String orderId, UUID workId) { }
}
