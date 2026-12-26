package com.tomatolive.support;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomatolive.auth.AuthPrincipal;
import com.tomatolive.orders.OrderResponse;
import com.tomatolive.orders.OrderService;
import com.tomatolive.orders.OrderStatus;
import com.tomatolive.shared.ApiException;
import com.tomatolive.tracking.TrackingService;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class SupportService {

    private final JdbcClient jdbc;
    private final OrderService orderService;
    private final TrackingService trackingService;
    private final DelayReasonService delayReasonService;
    private final GeminiClient geminiClient;

    public SupportService(
            JdbcClient jdbc,
            OrderService orderService,
            TrackingService trackingService,
            DelayReasonService delayReasonService,
            GeminiClient geminiClient) {
        this.jdbc = jdbc;
        this.orderService = orderService;
        this.trackingService = trackingService;
        this.delayReasonService = delayReasonService;
        this.geminiClient = geminiClient;
    }

    public record SupportAskResponse(
            String answer,
            @JsonProperty("order_id") UUID orderId,
            OrderStatus status,
            @JsonProperty("eta_minutes") Double etaMinutes,
            @JsonProperty("delay_reason") DelayReason delayReason,
            String source) {}

    public SupportAskResponse ask(AuthPrincipal caller, String question, UUID requestedOrderId) {
        UUID orderId = requestedOrderId != null ? requestedOrderId : findLatestOrderId(caller.userId());
        OrderResponse order = orderService.getOrder(caller, orderId);

        Double etaMinutes = trackingService.getRiderEtaMinutes(order);
        DelayReason delayReason = delayReasonService.evaluate(order);

        String llmAnswer = geminiClient.ask(caller, orderId, order.status(), question);
        if (llmAnswer != null) {
            return new SupportAskResponse(llmAnswer, orderId, order.status(), etaMinutes, delayReason, "llm");
        }

        String fallbackAnswer = buildFallbackAnswer(order.status(), etaMinutes, delayReason);
        return new SupportAskResponse(fallbackAnswer, orderId, order.status(), etaMinutes, delayReason, "fallback");
    }

    private UUID findLatestOrderId(UUID userId) {
        return jdbc.sql("""
                SELECT id FROM orders
                WHERE customer_id = :userId
                ORDER BY placed_at DESC
                LIMIT 1
                """)
                .param("userId", userId)
                .query((rs, n) -> UUID.fromString(rs.getString("id")))
                .optional()
                .orElseThrow(() -> new ApiException(
                        HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "No orders found for this user"));
    }

    static String buildFallbackAnswer(OrderStatus status, Double etaMinutes, DelayReason reason) {
        String etaText = etaMinutes == null
                ? "ETA is not available yet."
                : "Estimated arrival is in " + etaMinutes + " minutes.";

        String reasonText = switch (reason) {
            case PAYMENT_PENDING -> "We are waiting for payment confirmation.";
            case RESTAURANT_SLOW_ACCEPT -> "The restaurant is taking a bit longer than usual to accept your order.";
            case KITCHEN_DELAY -> "The restaurant kitchen is taking longer than usual to prepare your food.";
            case NO_RIDER_AVAILABLE -> "We are searching for an available rider nearby.";
            case OFFER_TIMEOUTS -> "Nearby riders did not accept yet; we are continuing to dispatch your order.";
            case RIDER_SLOW_PICKUP -> "A rider is assigned and on the way to pick up your order.";
            case RIDER_OFFLINE -> "Your assigned rider's location signal went offline briefly.";
            case TRANSIT_DELAY -> "Your rider is experiencing slower traffic in transit.";
            case CANCELLED -> "This order has been cancelled.";
            case ON_TIME -> "Your order is progressing on time.";
        };

        return "Your order is currently " + status.name() + ". " + reasonText + " " + etaText;
    }
}

