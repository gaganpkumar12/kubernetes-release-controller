package io.releasecontroller.orders;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class OrderController {
    private final OrderService orders;
    private final String probeToken;
    private final String repairToken;

    public OrderController(OrderService orders, @Value("${PROBE_TOKEN:}") String probeToken,
                           @Value("${REPAIR_TOKEN:}") String repairToken) {
        this.orders = orders;
        this.probeToken = probeToken;
        this.repairToken = repairToken;
    }

    @PostMapping("/orders")
    OrderService.Acknowledgement place(@Valid @RequestBody OrderCommand command) {
        if (command.orderId().startsWith("probe-")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The probe order namespace is reserved");
        }
        return orders.place(command, null);
    }

    @GetMapping("/orders/{id}")
    OrderService.OrderStatus status(@PathVariable String id) {
        return orders.status(id, false);
    }

    @PostMapping("/internal/probes/orders")
    OrderService.Acknowledgement probe(
            @RequestHeader(value = "X-Probe-Token", required = false) String token,
            @RequestHeader("X-Worker-Revision") @Pattern(regexp = "[a-zA-Z0-9_.:-]{1,128}") String workerRevision,
            @Valid @RequestBody OrderCommand command) {
        authorize(probeToken, token);
        if (!command.orderId().startsWith("probe-")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Probe order IDs must begin with probe-");
        }
        return orders.place(command, workerRevision);
    }

    @GetMapping("/internal/probes/orders/{id}")
    OrderService.OrderStatus probeStatus(
            @RequestHeader(value = "X-Probe-Token", required = false) String token, @PathVariable String id) {
        authorize(probeToken, token);
        return orders.status(id, true);
    }

    @PostMapping("/internal/repairs/orders/{id}")
    OrderService.RepairResult repair(
            @RequestHeader(value = "X-Repair-Token", required = false) String token,
            @PathVariable String id, @Valid @RequestBody RepairCommand repair) {
        if (OrdersApplication.isLegacyBuild()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        authorize(repairToken, token);
        return orders.repair(id, repair.repairId(), repair.reason());
    }

    private static void authorize(String configured, String supplied) {
        if (configured.isBlank() || supplied == null || !MessageDigest.isEqual(
                configured.getBytes(StandardCharsets.UTF_8), supplied.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "A valid scoped token is required");
        }
    }

    record RepairCommand(@NotNull UUID repairId, @NotBlank @Size(max = 300) String reason) { }
}
