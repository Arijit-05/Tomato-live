package com.tomatolive.support;

import com.tomatolive.auth.AuthPrincipal;
import com.tomatolive.orders.OrderResponse;
import com.tomatolive.orders.OrderService;
import com.tomatolive.tracking.TrackingService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class SupportTools {

    private final OrderService orderService;
    private final TrackingService trackingService;
    private final DelayReasonService delayReasonService;
    private final JdbcClient jdbc;

    public SupportTools(
            OrderService orderService,
            TrackingService trackingService,
            DelayReasonService delayReasonService,
            JdbcClient jdbc) {
        this.orderService = orderService;
        this.trackingService = trackingService;
        this.delayReasonService = delayReasonService;
        this.jdbc = jdbc;
    }

    public Map<String, Object> executeTool(String name, AuthPrincipal caller, UUID orderId) {
        return switch (name) {
            case "get_order" -> getOrder(caller, orderId);
            case "get_order_timeline" -> getOrderTimeline(caller, orderId);
            case "get_rider_eta" -> getRiderEta(caller, orderId);
            case "get_delay_reason" -> getDelayReason(caller, orderId);
            default -> Map.of("error", "Unknown tool: " + name);
        };
    }

    public Map<String, Object> getOrder(AuthPrincipal caller, UUID orderId) {
        OrderResponse order = orderService.getOrder(caller, orderId);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("order_id", order.id().toString());
        res.put("status", order.status().name());
        res.put("payment_status", order.paymentStatus().name());
        res.put("total", order.total());
        res.put("rider_assigned", order.riderId() != null);
        return res;
    }

    public Map<String, Object> getOrderTimeline(AuthPrincipal caller, UUID orderId) {
        orderService.getOrder(caller, orderId); // enforces ownership
        List<Map<String, Object>> events = jdbc.sql("""
                SELECT from_status, to_status, actor_role, created_at
                FROM order_events
                WHERE order_id = :orderId
                ORDER BY created_at ASC
                """)
                .param("orderId", orderId)
                .query((rs, n) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("from_status", rs.getString("from_status"));
                    row.put("to_status", rs.getString("to_status"));
                    row.put("actor_role", rs.getString("actor_role"));
                    row.put("created_at", rs.getTimestamp("created_at").toInstant().toString());
                    return row;
                })
                .list();
        return Map.of("order_id", orderId.toString(), "events", events);
    }

    public Map<String, Object> getRiderEta(AuthPrincipal caller, UUID orderId) {
        OrderResponse order = orderService.getOrder(caller, orderId);
        Double eta = trackingService.getRiderEtaMinutes(order);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("order_id", orderId.toString());
        res.put("eta_minutes", eta);
        return res;
    }

    public Map<String, Object> getDelayReason(AuthPrincipal caller, UUID orderId) {
        OrderResponse order = orderService.getOrder(caller, orderId);
        DelayReason reason = delayReasonService.evaluate(order);
        return Map.of("order_id", orderId.toString(), "delay_reason", reason.name());
    }
}

