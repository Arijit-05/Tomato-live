package com.tomatolive.dispatch;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomatolive.auth.AuthPrincipal;
import com.tomatolive.auth.Role;
import com.tomatolive.orders.OrderResponse;
import com.tomatolive.orders.OrderStatus;
import com.tomatolive.orders.PaymentStatus;
import com.tomatolive.shared.ApiException;
import com.tomatolive.support.DelayReason;
import com.tomatolive.support.DelayReasonService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin")
@Tag(name = "Admin", description = "Admin diagnostics and invariants")
@SecurityRequirement(name = "bearerAuth")
public class AdminController {

    private final JdbcClient jdbc;
    private final DelayReasonService delayReasonService;

    public AdminController(JdbcClient jdbc, DelayReasonService delayReasonService) {
        this.jdbc = jdbc;
        this.delayReasonService = delayReasonService;
    }

    public record InvariantsResponse(
            @JsonProperty("double_assignments") int doubleAssignments,
            @JsonProperty("over_capacity_riders") int overCapacityRiders) {}

    public record DelayedOrderSummary(
            @JsonProperty("order_id") UUID orderId,
            OrderStatus status,
            @JsonProperty("delay_reason") DelayReason delayReason) {}

    public record DelaysResponse(
            @JsonProperty("total_active") int totalActive,
            @JsonProperty("by_reason") Map<DelayReason, Integer> byReason,
            List<DelayedOrderSummary> orders) {}

    @GetMapping("/invariants")
    @Operation(summary = "Check system invariants (double assignments and over-capacity riders)")
    public InvariantsResponse invariants(@AuthenticationPrincipal AuthPrincipal caller) {
        if (caller.role() != Role.ADMIN) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Admin role required");
        }
        Integer doubleAssignments = jdbc.sql("""
                SELECT COUNT(*) FROM (
                    SELECT order_id FROM dispatch_offers
                    WHERE status = 'ACCEPTED'
                    GROUP BY order_id
                    HAVING COUNT(*) > 1
                ) t
                """)
                .query(Integer.class)
                .single();

        Integer overCapacity = jdbc.sql("""
                SELECT COUNT(*) FROM riders
                WHERE active_count < 0 OR active_count > capacity
                """)
                .query(Integer.class)
                .single();

        return new InvariantsResponse(
                doubleAssignments != null ? doubleAssignments : 0,
                overCapacity != null ? overCapacity : 0);
    }

    @GetMapping("/delays")
    @Operation(summary = "List active orders and their deterministic delay reasons")
    public DelaysResponse delays(@AuthenticationPrincipal AuthPrincipal caller) {
        if (caller.role() != Role.ADMIN) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Admin role required");
        }
        List<OrderResponse> activeOrders = jdbc.sql("""
                SELECT * FROM orders
                WHERE status NOT IN ('DELIVERED', 'CANCELLED')
                ORDER BY placed_at ASC
                """)
                .query((rs, n) -> {
                    String riderRaw = rs.getString("rider_id");
                    return new OrderResponse(
                            UUID.fromString(rs.getString("id")),
                            UUID.fromString(rs.getString("customer_id")),
                            UUID.fromString(rs.getString("restaurant_id")),
                            riderRaw == null ? null : UUID.fromString(riderRaw),
                            OrderStatus.valueOf(rs.getString("status")),
                            PaymentStatus.valueOf(rs.getString("payment_status")),
                            rs.getBigDecimal("total"),
                            rs.getDouble("pickup_lat"),
                            rs.getDouble("pickup_lng"),
                            rs.getDouble("delivery_lat"),
                            rs.getDouble("delivery_lng"),
                            toInstant(rs.getTimestamp("placed_at")),
                            toInstant(rs.getTimestamp("accepted_at")),
                            toInstant(rs.getTimestamp("ready_at")),
                            toInstant(rs.getTimestamp("picked_up_at")),
                            toInstant(rs.getTimestamp("delivered_at")),
                            toInstant(rs.getTimestamp("cancelled_at")),
                            toInstant(rs.getTimestamp("updated_at")));
                })
                .list();

        Map<DelayReason, Integer> counts = new EnumMap<>(DelayReason.class);
        List<DelayedOrderSummary> summaries = activeOrders.stream()
                .map(o -> {
                    DelayReason r = delayReasonService.evaluate(o);
                    counts.merge(r, 1, Integer::sum);
                    return new DelayedOrderSummary(o.id(), o.status(), r);
                })
                .toList();

        return new DelaysResponse(activeOrders.size(), counts, summaries);
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
