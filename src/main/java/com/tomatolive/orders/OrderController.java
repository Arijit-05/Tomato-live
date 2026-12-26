package com.tomatolive.orders;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomatolive.auth.AuthPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/orders")
@Tag(name = "Orders", description = "Order creation, retrieval, and state transitions")
@SecurityRequirement(name = "bearerAuth")
public class OrderController {

    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
    }

    public record CreateOrderRequest(
            @JsonProperty("restaurant_id") @NotNull UUID restaurantId,
            List<OrderService.OrderItem> items,
            BigDecimal total,
            OrderService.LatLng delivery) {}

    public record UpdateStatusRequest(@NotNull OrderStatus status) {}

    @PostMapping
    @Operation(summary = "Create an order (requires Idempotency-Key header)")
    public ResponseEntity<OrderResponse> createOrder(
            @AuthenticationPrincipal AuthPrincipal caller,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody CreateOrderRequest req) {
        var cmd = new OrderService.CreateOrderCommand(
                req.restaurantId(), req.items(), req.total(), req.delivery());
        var result = orderService.createOrder(caller, idempotencyKey, cmd);
        HttpStatus status = result.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).body(result.order());
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get order by ID")
    public OrderResponse getOrder(
            @AuthenticationPrincipal AuthPrincipal caller,
            @PathVariable UUID id) {
        return orderService.getOrder(caller, id);
    }

    @PostMapping("/{id}/status")
    @Operation(summary = "Transition order status")
    public OrderResponse updateStatus(
            @AuthenticationPrincipal AuthPrincipal caller,
            @PathVariable UUID id,
            @Valid @RequestBody UpdateStatusRequest req) {
        return orderService.transitionStatus(caller, id, req.status());
    }
}

