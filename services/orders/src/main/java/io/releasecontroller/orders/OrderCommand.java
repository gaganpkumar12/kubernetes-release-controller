package io.releasecontroller.orders;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;

public record OrderCommand(
        @NotNull @Pattern(regexp = "[a-zA-Z0-9_.:-]{1,128}") String orderId,
        @Min(1) @Max(2) int contractVersion,
        @NotEmpty @Size(max = 100) List<@NotNull @Valid Item> items,
        ShippingMethod shippingMethod) {

    public record Item(
            @NotNull @Pattern(regexp = "[a-zA-Z0-9_.:-]{1,80}") String sku,
            @Min(1) @Max(1_000_000) int quantity) { }

    public enum ShippingMethod {
        STANDARD, EXPRESS
    }
}
