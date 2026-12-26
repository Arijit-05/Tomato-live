package com.tomatolive.orders;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record OrderResponse(
        UUID id,
        @JsonProperty("customer_id") UUID customerId,
        @JsonProperty("restaurant_id") UUID restaurantId,
        @JsonProperty("rider_id") UUID riderId,
        OrderStatus status,
        @JsonProperty("payment_status") PaymentStatus paymentStatus,
        BigDecimal total,
        @JsonProperty("pickup_lat") double pickupLat,
        @JsonProperty("pickup_lng") double pickupLng,
        @JsonProperty("delivery_lat") double deliveryLat,
        @JsonProperty("delivery_lng") double deliveryLng,
        @JsonProperty("placed_at") Instant placedAt,
        @JsonProperty("accepted_at") Instant acceptedAt,
        @JsonProperty("ready_at") Instant readyAt,
        @JsonProperty("picked_up_at") Instant pickedUpAt,
        @JsonProperty("delivered_at") Instant deliveredAt,
        @JsonProperty("cancelled_at") Instant cancelledAt,
        @JsonProperty("updated_at") Instant updatedAt) {}

