package com.tomatolive.orders;

import com.tomatolive.auth.AuthPrincipal;
import com.tomatolive.auth.Role;
import com.tomatolive.dispatch.DispatchQueue;
import com.tomatolive.riders.RiderLocationService;
import com.tomatolive.shared.ApiException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@Service
public class OrderService {

    private final JdbcClient jdbc;
    private final TransactionTemplate txTemplate;
    private final ObjectMapper objectMapper;
    private final DispatchQueue dispatchQueue;
    private final StringRedisTemplate redis;

    public OrderService(
            JdbcClient jdbc,
            PlatformTransactionManager txManager,
            ObjectMapper objectMapper,
            DispatchQueue dispatchQueue,
            StringRedisTemplate redis) {
        this.jdbc = jdbc;
        this.txTemplate = new TransactionTemplate(txManager);
        this.objectMapper = objectMapper;
        this.dispatchQueue = dispatchQueue;
        this.redis = redis;
    }

    public record OrderItem(String name, int qty, BigDecimal price) {}

    public record LatLng(double lat, double lng) {}

    public record CreateOrderCommand(
            UUID restaurantId,
            List<OrderItem> items,
            BigDecimal total,
            LatLng delivery) {}

    public record CreateOrderResult(OrderResponse order, boolean created) {}

    public CreateOrderResult createOrder(AuthPrincipal caller, String idempotencyKey, CreateOrderCommand cmd) {
        if (caller.role() != Role.CUSTOMER) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Only customers can place orders");
        }
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MISSING_IDEMPOTENCY_KEY",
                    "Idempotency-Key header is required");
        }

        BigDecimal computedTotal = computeTotal(cmd);
        String itemsJson = cmd.items() == null ? null : objectMapper.writeValueAsString(cmd.items());
        String requestHash = sha256Hex(objectMapper.writeValueAsString(cmd));

        try {
            OrderResponse created = txTemplate.execute(status -> {
                var restCoords = jdbc.sql("SELECT lat, lng FROM users WHERE id = :id AND role = 'restaurant'")
                        .param("id", cmd.restaurantId())
                        .query((rs, n) -> new LatLng(rs.getDouble("lat"), rs.getDouble("lng")))
                        .optional()
                        .orElseThrow(() -> new ApiException(
                                HttpStatus.NOT_FOUND, "RESTAURANT_NOT_FOUND", "Restaurant not found"));

                LatLng deliveryCoords = cmd.delivery();
                if (deliveryCoords == null) {
                    deliveryCoords = jdbc.sql("SELECT lat, lng FROM users WHERE id = :id")
                            .param("id", caller.userId())
                            .query((rs, n) -> new LatLng(rs.getDouble("lat"), rs.getDouble("lng")))
                            .single();
                }

                OrderResponse order = jdbc.sql("""
                        INSERT INTO orders (
                            customer_id, restaurant_id, status, payment_status,
                            items, total, pickup_lat, pickup_lng, delivery_lat, delivery_lng
                        ) VALUES (
                            :customerId, :restaurantId, 'PLACED', 'PENDING',
                            CAST(:items AS jsonb), :total, :pickupLat, :pickupLng, :deliveryLat, :deliveryLng
                        )
                        RETURNING *
                        """)
                        .param("customerId", caller.userId())
                        .param("restaurantId", cmd.restaurantId())
                        .param("items", itemsJson)
                        .param("total", computedTotal)
                        .param("pickupLat", restCoords.lat())
                        .param("pickupLng", restCoords.lng())
                        .param("deliveryLat", deliveryCoords.lat())
                        .param("deliveryLng", deliveryCoords.lng())
                        .query((rs, n) -> mapOrder(rs))
                        .single();

                jdbc.sql("""
                        INSERT INTO order_events (order_id, from_status, to_status, actor_id, actor_role)
                        VALUES (:orderId, NULL, 'PLACED', :actorId, :actorRole)
                        """)
                        .param("orderId", order.id())
                        .param("actorId", caller.userId())
                        .param("actorRole", caller.role().value())
                        .update();

                jdbc.sql("""
                        INSERT INTO order_idempotency (customer_id, idempotency_key, request_hash, order_id)
                        VALUES (:customerId, :key, :hash, :orderId)
                        """)
                        .param("customerId", caller.userId())
                        .param("key", idempotencyKey)
                        .param("hash", requestHash)
                        .param("orderId", order.id())
                        .update();

                return order;
            });
            return new CreateOrderResult(created, true);
        } catch (DuplicateKeyException dup) {
            var existing = jdbc.sql("""
                    SELECT request_hash, order_id
                    FROM order_idempotency
                    WHERE customer_id = :customerId AND idempotency_key = :key
                    """)
                    .param("customerId", caller.userId())
                    .param("key", idempotencyKey)
                    .query((rs, n) -> new IdempotencyRow(
                            rs.getString("request_hash"),
                            UUID.fromString(rs.getString("order_id"))))
                    .single();

            if (!existing.requestHash().equals(requestHash)) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key reused with a different request body");
            }
            OrderResponse order = findOrderById(existing.orderId());
            return new CreateOrderResult(order, false);
        }
    }

    public OrderResponse getOrder(AuthPrincipal caller, UUID orderId) {
        OrderResponse order = findOrderById(orderId);
        if (!canViewOrder(caller, order)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "You cannot access this order");
        }
        return order;
    }

    public OrderResponse transitionStatus(AuthPrincipal caller, UUID orderId, OrderStatus targetStatus) {
        return txTemplate.execute(txStatus -> {
            OrderResponse order = jdbc.sql("SELECT * FROM orders WHERE id = :id FOR UPDATE")
                    .param("id", orderId)
                    .query((rs, n) -> mapOrder(rs))
                    .optional()
                    .orElseThrow(() -> new ApiException(
                            HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));

            if (!canViewOrder(caller, order)) {
                throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "You cannot act on this order");
            }

            validateTransition(caller, order, targetStatus);

            String timestampCol = switch (targetStatus) {
                case ACCEPTED -> "accepted_at";
                case READY -> "ready_at";
                case PICKED_UP -> "picked_up_at";
                case DELIVERED -> "delivered_at";
                case CANCELLED -> "cancelled_at";
                case PLACED -> throw new IllegalStateException("Unexpected target PLACED");
            };

            OrderResponse updated = jdbc.sql("""
                    UPDATE orders
                    SET status = :status, %s = now(), updated_at = now()
                    WHERE id = :id
                    RETURNING *
                    """.formatted(timestampCol))
                    .param("status", targetStatus.name())
                    .param("id", orderId)
                    .query((rs, n) -> mapOrder(rs))
                    .single();

            jdbc.sql("""
                    INSERT INTO order_events (order_id, from_status, to_status, actor_id, actor_role)
                    VALUES (:orderId, :fromStatus, :toStatus, :actorId, :actorRole)
                    """)
                    .param("orderId", orderId)
                    .param("fromStatus", order.status().name())
                    .param("toStatus", targetStatus.name())
                    .param("actorId", caller.userId())
                    .param("actorRole", caller.role().value())
                    .update();

            if (targetStatus == OrderStatus.DELIVERED || targetStatus == OrderStatus.CANCELLED) {
                if (order.riderId() != null) {
                    jdbc.sql("""
                            UPDATE riders
                            SET active_count = GREATEST(0, active_count - 1)
                            WHERE id = :riderId
                            """)
                            .param("riderId", order.riderId())
                            .update();
                }
                jdbc.sql("""
                        UPDATE dispatch_offers
                        SET status = 'CANCELLED', updated_at = now()
                        WHERE order_id = :orderId AND status IN ('PENDING', 'ACCEPTED')
                        """)
                        .param("orderId", orderId)
                        .update();
            }

            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    String statusEvent = objectMapper.writeValueAsString(java.util.Map.of(
                            "type", "status",
                            "order_id", orderId.toString(),
                            "status", targetStatus.name(),
                            "ts", Instant.now().toEpochMilli()));
                    redis.convertAndSend(RiderLocationService.orderEventsChannel(orderId.toString()), statusEvent);

                    if (targetStatus == OrderStatus.READY) {
                        dispatchQueue.enqueueDispatch(orderId, 0);
                    } else if (targetStatus == OrderStatus.PICKED_UP) {
                        if (Boolean.TRUE.equals(redis.hasKey("order:meta:" + orderId))) {
                            redis.opsForHash().put("order:meta:" + orderId, "status", "PICKED_UP");
                        }
                    } else if (targetStatus == OrderStatus.DELIVERED || targetStatus == OrderStatus.CANCELLED) {
                        dispatchQueue.markOrderAssignedOrDone(orderId);
                        if (order.riderId() != null) {
                            redis.opsForSet().remove(
                                    RiderLocationService.riderActiveOrdersKey(order.riderId()),
                                    orderId.toString());
                        }
                        redis.delete("order:meta:" + orderId);
                    }
                }
            });

            return updated;
        });
    }

    private static void validateTransition(AuthPrincipal caller, OrderResponse order, OrderStatus target) {
        OrderStatus current = order.status();
        Role role = caller.role();

        boolean allowed = switch (target) {
            case ACCEPTED -> role == Role.RESTAURANT
                    && current == OrderStatus.PLACED
                    && order.paymentStatus() == PaymentStatus.PAID;
            case READY -> role == Role.RESTAURANT
                    && current == OrderStatus.ACCEPTED;
            case PICKED_UP -> role == Role.RIDER
                    && caller.userId().equals(order.riderId())
                    && current == OrderStatus.READY;
            case DELIVERED -> role == Role.RIDER
                    && caller.userId().equals(order.riderId())
                    && current == OrderStatus.PICKED_UP;
            case CANCELLED -> (role == Role.CUSTOMER && current == OrderStatus.PLACED)
                    || (role == Role.RESTAURANT && (current == OrderStatus.PLACED || current == OrderStatus.ACCEPTED))
                    || (role == Role.ADMIN && (current == OrderStatus.PLACED
                            || current == OrderStatus.ACCEPTED
                            || current == OrderStatus.READY));
            case PLACED -> false;
        };

        if (!allowed) {
            throw new ApiException(HttpStatus.CONFLICT, "ILLEGAL_TRANSITION",
                    "Cannot transition order from " + current + " to " + target + " as " + role.value());
        }
    }

    private static boolean canViewOrder(AuthPrincipal caller, OrderResponse order) {
        Role role = caller.role();
        if (role == Role.ADMIN) {
            return true;
        }
        if (role == Role.CUSTOMER) {
            return caller.userId().equals(order.customerId());
        }
        if (role == Role.RESTAURANT) {
            return caller.userId().equals(order.restaurantId());
        }
        return caller.userId().equals(order.riderId());
    }

    private OrderResponse findOrderById(UUID orderId) {
        return jdbc.sql("SELECT * FROM orders WHERE id = :id")
                .param("id", orderId)
                .query((rs, n) -> mapOrder(rs))
                .optional()
                .orElseThrow(() -> new ApiException(
                        HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));
    }

    private static BigDecimal computeTotal(CreateOrderCommand cmd) {
        if (cmd.items() != null && !cmd.items().isEmpty()) {
            BigDecimal sum = BigDecimal.ZERO;
            for (OrderItem item : cmd.items()) {
                if (item.qty() <= 0 || item.price() == null || item.price().compareTo(BigDecimal.ZERO) <= 0) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_ITEMS",
                            "Each item must have positive qty and price");
                }
                sum = sum.add(item.price().multiply(BigDecimal.valueOf(item.qty())));
            }
            return sum;
        }
        if (cmd.total() == null || cmd.total().compareTo(BigDecimal.ZERO) <= 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_TOTAL",
                    "Either items or a positive total is required");
        }
        return cmd.total();
    }

    private static OrderResponse mapOrder(java.sql.ResultSet rs) throws java.sql.SQLException {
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
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    private static String sha256Hex(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private record IdempotencyRow(String requestHash, UUID orderId) {}
}

