package dev.tapri.dispatch.orders;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

public final class OrderDtos {
    private OrderDtos() {}

    public record Item(String name, @Min(1) Integer qty, @NotNull @DecimalMin("0") BigDecimal price) {}

    public record Drop(@NotNull @DecimalMin("-90") @DecimalMax("90") Double lat,
                       @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng) {}

    public record CreateOrder(@JsonProperty("restaurant_id") @NotNull UUID restaurantId,
                              @NotEmpty @Size(max = 50) List<@Valid @NotNull Item> items,
                              @Valid Drop drop) {}

    public record StatusChange(@NotNull
                               @Pattern(regexp = "PLACED|ACCEPTED|READY|PICKED_UP|DELIVERED|CANCELLED") String status) {}
}
