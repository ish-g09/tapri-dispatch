package dev.tapri.dispatch.orders;

import dev.tapri.dispatch.common.Auth;
import dev.tapri.dispatch.orders.OrderDtos.CreateOrder;
import dev.tapri.dispatch.orders.OrderDtos.StatusChange;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
@Tag(name = "orders")
public class OrderController {
    private final OrderService orders;

    public OrderController(OrderService orders) {
        this.orders = orders;
    }

    @PostMapping
    @Auth.Required("customer")
    @Operation(summary = "Place an order (Idempotency-Key header required)")
    public ResponseEntity<Object> create(@RequestAttribute("user") Auth.User user,
                                         @RequestHeader("Idempotency-Key") String key,
                                         @Valid @RequestBody CreateOrder body) {
        if (key.isBlank() || key.length() > 128) {
            throw new dev.tapri.dispatch.common.AppException(400, "VALIDATION_ERROR", "Idempotency-Key must be 1-128 characters");
        }
        OrderService.Result r = orders.create(user.id(), key, body);
        return ResponseEntity.status(r.status()).body(r.body());
    }

    @GetMapping("/{id}")
    @Auth.Required
    public Map<String, Object> get(@RequestAttribute("user") Auth.User user, @PathVariable UUID id) {
        return orders.get(id, user);
    }

    @PostMapping("/{id}/status")
    @Auth.Required
    @Operation(summary = "Move an order along its state machine")
    public Map<String, Object> status(@RequestAttribute("user") Auth.User user, @PathVariable UUID id,
                                      @Valid @RequestBody StatusChange body) {
        return orders.changeStatus(id, body.status(), user);
    }
}
