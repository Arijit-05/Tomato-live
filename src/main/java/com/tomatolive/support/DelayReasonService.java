package com.tomatolive.support;

import com.tomatolive.orders.OrderResponse;
import com.tomatolive.orders.OrderStatus;
import com.tomatolive.orders.PaymentStatus;
import com.tomatolive.riders.RiderLocationService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class DelayReasonService {

    private final JdbcClient jdbc;
    private final StringRedisTemplate redis;
    private final Clock clock;
    private final long offlineTimeoutMs;

    public DelayReasonService(
            JdbcClient jdbc,
            StringRedisTemplate redis,
            Clock clock,
            @Value("${rider.offline-timeout-ms:60000}") long offlineTimeoutMs) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.clock = clock;
        this.offlineTimeoutMs = offlineTimeoutMs;
    }

    public DelayReason evaluate(OrderResponse order) {
        Instant now = clock.instant();
        OrderStatus status = order.status();

        if (status == OrderStatus.CANCELLED) {
            return DelayReason.CANCELLED;
        }
        if (status == OrderStatus.DELIVERED) {
            return DelayReason.ON_TIME;
        }
        if (status == OrderStatus.PLACED) {
            if (order.paymentStatus() == PaymentStatus.PENDING) {
                return DelayReason.PAYMENT_PENDING;
            }
            if (minutesSince(order.placedAt(), now) > 5) {
                return DelayReason.RESTAURANT_SLOW_ACCEPT;
            }
            return DelayReason.ON_TIME;
        }
        if (status == OrderStatus.ACCEPTED) {
            if (minutesSince(order.acceptedAt(), now) > 12) {
                return DelayReason.KITCHEN_DELAY;
            }
            return DelayReason.ON_TIME;
        }

        // Check rider liveness if a rider is assigned (READY or PICKED_UP)
        if (order.riderId() != null) {
            Double lastSeen = redis.opsForZSet().score(
                    RiderLocationService.RIDERS_LASTSEEN_KEY,
                    order.riderId().toString());
            if (lastSeen == null || lastSeen < (clock.millis() - offlineTimeoutMs)) {
                return DelayReason.RIDER_OFFLINE;
            }
        }

        if (status == OrderStatus.READY) {
            if (order.riderId() == null) {
                Integer expiredOffers = jdbc.sql("""
                        SELECT COUNT(*) FROM dispatch_offers
                        WHERE order_id = :orderId AND status = 'EXPIRED'
                        """)
                        .param("orderId", order.id())
                        .query(Integer.class)
                        .single();
                if (expiredOffers != null && expiredOffers >= 2) {
                    return DelayReason.OFFER_TIMEOUTS;
                }
                if (minutesSince(order.readyAt(), now) > 2) {
                    return DelayReason.NO_RIDER_AVAILABLE;
                }
                return DelayReason.ON_TIME;
            }
            if (minutesSince(order.readyAt(), now) > 10) {
                return DelayReason.RIDER_SLOW_PICKUP;
            }
            return DelayReason.ON_TIME;
        }

        if (status == OrderStatus.PICKED_UP) {
            if (minutesSince(order.pickedUpAt(), now) > 25) {
                return DelayReason.TRANSIT_DELAY;
            }
            return DelayReason.ON_TIME;
        }

        return DelayReason.ON_TIME;
    }

    private static double minutesSince(Instant then, Instant now) {
        if (then == null) {
            return 0.0;
        }
        return Math.max(0.0, Duration.between(then, now).toSeconds() / 60.0);
    }
}

