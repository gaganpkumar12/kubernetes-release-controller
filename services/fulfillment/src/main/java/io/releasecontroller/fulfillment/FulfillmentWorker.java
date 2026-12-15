package io.releasecontroller.fulfillment;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class FulfillmentWorker {
    private static final String LIVE_CLAIM = "w.lane = 'live'";
    private static final String PROBE_CLAIM = "w.lane = 'probe' AND w.expected_worker_revision = ?";
    private final JdbcTemplate jdbc;
    private final String revision;
    private final boolean legacy;

    public FulfillmentWorker(JdbcTemplate jdbc, @Value("${APP_REVISION:local-fulfillment}") String revision,
                             @Value("${SCHEMA_COMPAT:expanded}") String compatibility) {
        this.jdbc = jdbc;
        this.revision = revision;
        this.legacy = switch (FulfillmentApplication.isLegacyBuild() ? "legacy" : compatibility) {
            case "legacy" -> true;
            case "expanded" -> false;
            default -> throw new IllegalArgumentException("Unknown SCHEMA_COMPAT");
        };
    }

    @Transactional
    public List<Claim> claimBatch(int limit, String owner, Duration lease, boolean probe) {
        String query = """
                WITH next_work AS (
                    SELECT w.work_id FROM orders.fulfillment_work w
                    WHERE %s
                      AND w.status <> 'COMPLETED'
                      AND (w.status = 'PENDING' OR w.lease_until <= statement_timestamp())
                    ORDER BY w.created_at, w.work_id
                    LIMIT ? FOR UPDATE SKIP LOCKED
                )
                UPDATE orders.fulfillment_work w
                SET status = 'CLAIMED', claim_owner = ?, claim_revision = ?, generation = generation + 1,
                    lease_until = statement_timestamp() + (? * INTERVAL '1 millisecond')
                FROM next_work
                WHERE w.work_id = next_work.work_id
                RETURNING w.work_id, w.generation
                """.formatted(probe ? PROBE_CLAIM : LIVE_CLAIM);
        Object[] parameters = probe
                ? new Object[] {revision, limit, owner, revision, lease.toMillis()}
                : new Object[] {limit, owner, revision, lease.toMillis()};
        return jdbc.query(query, (row, index) -> new Claim(row.getObject(1, UUID.class), row.getLong(2)),
                parameters);
    }

    @Transactional
    public Optional<Completion> complete(UUID workId, long generation, String owner) {
        return completeClaims(List.of(new Claim(workId, generation)), owner).stream().findFirst();
    }

    @Transactional
    public List<Completion> completeBatch(List<Claim> claims, String owner) {
        return claims.isEmpty() ? List.of() : completeClaims(claims, owner);
    }

    private List<Completion> completeClaims(List<Claim> claims, String owner) {
        var ids = new SqlArrayValue("uuid", claims.stream().map(Claim::workId).toArray());
        var generations = new SqlArrayValue("int8", claims.stream().map(Claim::generation).toArray());
        String query = """
                WITH requested AS (
                    SELECT * FROM unnest(?::uuid[], ?::bigint[]) AS c(work_id, generation)
                ), finished AS (
                    UPDATE orders.fulfillment_work w
                    SET status = 'COMPLETED', completed_at = clock_timestamp(), lease_until = NULL
                    FROM requested r
                    WHERE w.work_id = r.work_id AND w.generation = r.generation
                      AND w.claim_owner = ? AND w.claim_revision = ?
                      AND w.status = 'CLAIMED' AND w.lease_until > clock_timestamp()
                      AND (w.lane = 'live' OR w.expected_worker_revision = ?)
                    RETURNING w.order_id, w.work_id, w.generation, w.claim_revision, w.lane, w.completed_at
                ), written AS (
                    INSERT INTO fulfillment.artifact
                        (order_id, work_id, claim_generation, revision, lane, completed_at%s)
                    SELECT f.order_id, f.work_id, f.generation, f.claim_revision, f.lane, f.completed_at%s
                    FROM finished f JOIN orders.orders o USING (order_id)
                    RETURNING order_id, lane
                )
                SELECT written.lane, o.acceptance_revision FROM written JOIN orders.orders o USING (order_id)
                """.formatted(legacy ? "" : ", shipping_method",
                        legacy ? "" : ", COALESCE(o.shipping_method, 'STANDARD')");
        return jdbc.query(query, (row, index) -> new Completion(row.getString(1), row.getString(2)),
                ids, generations, owner, revision, revision);
    }

    public record Claim(UUID workId, long generation) { }
    public record Completion(String lane, String acceptanceRevision) { }
}
