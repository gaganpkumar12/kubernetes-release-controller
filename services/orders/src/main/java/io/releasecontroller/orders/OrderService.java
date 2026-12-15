package io.releasecontroller.orders;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

@Service
public class OrderService {
    private static final String LIVE = "live";
    private static final String PROBE = "probe";

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final MeterRegistry metrics;
    private final String revision;
    private final String cell;
    private final String repairActor;
    private final boolean legacy;
    private final boolean dropWork;

    public OrderService(
            JdbcTemplate jdbc,
            ObjectMapper mapper,
            MeterRegistry metrics,
            @Value("${APP_REVISION:local-orders}") String revision,
            @Value("${CELL_ID:local}") String cell,
            @Value("${REPAIR_ACTOR:order-operator}") String repairActor,
            @Value("${SCHEMA_COMPAT:expanded}") String compatibility) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.metrics = metrics;
        this.revision = revision;
        this.cell = cell;
        this.repairActor = repairActor;
        this.legacy = switch (OrdersApplication.isLegacyBuild() ? "legacy" : compatibility) {
            case "legacy" -> true;
            case "expanded" -> false;
            default -> throw new IllegalArgumentException("Unknown SCHEMA_COMPAT");
        };
        this.dropWork = OrdersApplication.isSandboxFaultBuild();
    }

    @Transactional
    public Acknowledgement place(OrderCommand command, String workerRevision) {
        String lane = workerRevision == null ? LIVE : PROBE;
        String fingerprint = fingerprint(command);
        if (legacy && (command.contractVersion() != 1 || command.shippingMethod() != null)) {
            Acknowledgement existing = findRetry(command.orderId(), lane, workerRevision, fingerprint);
            if (existing != null) {
                return existing;
            }
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Use contract version 1 with the legacy writer");
        }

        String items = asJson(command.items());
        var inserted = legacy
                ? jdbc.queryForList("""
                        INSERT INTO orders.orders (order_id, request_fingerprint, contract_version, items,
                            acceptance_revision, lane, expected_worker_revision)
                        VALUES (?, ?, ?, CAST(? AS jsonb), ?, ?, ?)
                        ON CONFLICT (order_id) DO NOTHING RETURNING accepted_at
                        """, OffsetDateTime.class, command.orderId(), fingerprint, command.contractVersion(),
                        items, revision, lane, workerRevision)
                : jdbc.queryForList("""
                        INSERT INTO orders.orders (order_id, request_fingerprint, contract_version, items,
                            acceptance_revision, lane, expected_worker_revision, shipping_method)
                        VALUES (?, ?, ?, CAST(? AS jsonb), ?, ?, ?, ?)
                        ON CONFLICT (order_id) DO NOTHING RETURNING accepted_at
                        """, OffsetDateTime.class, command.orderId(), fingerprint, command.contractVersion(),
                        items, revision, lane, workerRevision, shippingMethod(command));
        if (inserted.isEmpty()) {
            return Objects.requireNonNull(findRetry(command.orderId(), lane, workerRevision, fingerprint));
        }
        if (!dropWork) {
            publishWork(command.orderId(), command.contractVersion(), lane, workerRevision);
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                metrics.counter("orders.accepted", "cell", cell, "revision", revision, "lane", lane).increment();
            }
        });
        return new Acknowledgement(command.orderId(), "ACCEPTED", inserted.getFirst().toInstant());
    }

    public OrderStatus status(String orderId, boolean probe) {
        return jdbc.query("""
                SELECT o.order_id, o.accepted_at, o.acceptance_revision, f.completed_at, f.revision
                FROM orders.orders o
                LEFT JOIN fulfillment.artifact f ON f.order_id = o.order_id
                WHERE o.order_id = ? AND o.lane = ?
                """, (row, index) -> {
            Instant completedAt = instant(row, "completed_at");
            return new OrderStatus(row.getString("order_id"), completedAt == null ? "ACCEPTED" : "COMPLETED",
                    instant(row, "accepted_at"), completedAt, row.getString("acceptance_revision"),
                    row.getString("revision"));
        }, orderId, probe ? PROBE : LIVE).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found"));
    }

    @Transactional
    public RepairResult repair(String orderId, UUID repairId, String reason) {
        RepairTarget target = jdbc.query("""
                SELECT contract_version, lane, expected_worker_revision FROM orders.orders
                WHERE order_id = ? AND lane = 'live' FOR NO KEY UPDATE
                """, (row, index) -> new RepairTarget(row.getInt(1), row.getString(2), row.getString(3)),
                orderId).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Live order not found"));
        var existing = jdbc.query("""
                SELECT repair_id, order_id, reason, new_work_id, repaired_at FROM orders.repair_event
                WHERE order_id = ? OR repair_id = ?
                """, (row, index) -> new ExistingRepair(row.getObject(1, UUID.class), row.getString(2),
                row.getString(3), row.getObject(4, UUID.class), instant(row, "repaired_at")), orderId, repairId);
        if (!existing.isEmpty()) {
            ExistingRepair event = existing.getFirst();
            if (existing.size() != 1 || !event.repairId().equals(repairId)
                    || !event.orderId().equals(orderId) || !event.reason().equals(reason)) {
                throw conflict("Repair identity or order already used");
            }
            return new RepairResult(repairId, orderId, event.workId(), event.repairedAt());
        }
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM orders.fulfillment_work WHERE order_id = ?)
                    OR EXISTS (SELECT 1 FROM fulfillment.artifact WHERE order_id = ?)
                """, Boolean.class, orderId, orderId))) {
            throw conflict("Only orders with missing work and effects are eligible");
        }
        UUID work = publishWork(orderId, target.contractVersion(), target.lane(), target.workerRevision());
        var inserted = jdbc.queryForList("""
                INSERT INTO orders.repair_event (repair_id, order_id, reason, actor, original_effect, new_work_id)
                VALUES (?, ?, ?, ?, 'WORK_AND_ARTIFACT_MISSING', ?)
                ON CONFLICT DO NOTHING RETURNING repaired_at
                """, OffsetDateTime.class, repairId, orderId, reason, repairActor, work);
        if (inserted.isEmpty()) {
            throw conflict("Repair identity or order already used");
        }
        return new RepairResult(repairId, orderId, work, inserted.getFirst().toInstant());
    }

    private UUID publishWork(String orderId, int contractVersion, String lane, String workerRevision) {
        UUID workId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO orders.fulfillment_work (work_id, order_id, contract_version, lane, expected_worker_revision)
                VALUES (?, ?, ?, ?, ?)
                """, workId, orderId, contractVersion, lane, workerRevision);
        return workId;
    }

    private Acknowledgement findRetry(String orderId, String lane, String workerRevision, String fingerprint) {
        return jdbc.query("""
                SELECT request_fingerprint, accepted_at, lane, expected_worker_revision FROM orders.orders
                WHERE order_id = ?
                """, (row, index) -> {
            if (!lane.equals(row.getString("lane")) || !Objects.equals(workerRevision, row.getString(4))
                    || !fingerprint.equals(row.getString("request_fingerprint"))) {
                throw conflict("Order ID is already bound to a different request");
            }
            return new Acknowledgement(orderId, "ACCEPTED", instant(row, "accepted_at"));
        }, orderId).stream().findFirst().orElse(null);
    }

    private String fingerprint(OrderCommand command) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(mapper.writeValueAsBytes(command)));
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Cannot compute order fingerprint", e);
        }
    }

    private String asJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot encode order items", e);
        }
    }

    private static String shippingMethod(OrderCommand command) {
        return command.shippingMethod() == null ? "STANDARD" : command.shippingMethod().name();
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        OffsetDateTime timestamp = row.getObject(column, OffsetDateTime.class);
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }

    private record ExistingRepair(UUID repairId, String orderId, String reason, UUID workId, Instant repairedAt) { }
    private record RepairTarget(int contractVersion, String lane, String workerRevision) { }

    public record Acknowledgement(String orderId, String status, Instant acceptedAt) { }
    public record OrderStatus(String orderId, String status, Instant acceptedAt, Instant completedAt,
                              String acceptanceRevision, String workerRevision) { }
    public record RepairResult(UUID repairId, String orderId, UUID workId, Instant repairedAt) { }
}
