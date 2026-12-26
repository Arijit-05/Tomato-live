package com.tomatolive.riders;

import com.tomatolive.auth.AuthPrincipal;
import com.tomatolive.auth.Role;
import com.tomatolive.orders.OrderStatus;
import com.tomatolive.shared.ApiException;
import com.tomatolive.tracking.EtaCalculator;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
public class RiderLocationService {

    public static final String RIDERS_GEO_KEY = "riders:geo";
    public static final String RIDERS_LASTSEEN_KEY = "riders:lastseen";

    private final StringRedisTemplate redis;
    private final Clock clock;
    private final ObjectMapper objectMapper;

    public RiderLocationService(StringRedisTemplate redis, Clock clock, ObjectMapper objectMapper) {
        this.redis = redis;
        this.clock = clock;
        this.objectMapper = objectMapper;
    }

    public static String riderActiveOrdersKey(UUID riderId) {
        return "rider:active_orders:" + riderId;
    }

    public static String orderEventsChannel(String orderId) {
        return "order:events:" + orderId;
    }

    public void pingLocation(AuthPrincipal caller, UUID riderId, double lat, double lng) {
        if (caller.role() != Role.RIDER || !caller.userId().equals(riderId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "Riders can only update their own location");
        }

        long nowMs = clock.millis();
        byte[] geoKey = RIDERS_GEO_KEY.getBytes(StandardCharsets.UTF_8);
        byte[] lastSeenKey = RIDERS_LASTSEEN_KEY.getBytes(StandardCharsets.UTF_8);
        byte[] member = riderId.toString().getBytes(StandardCharsets.UTF_8);

        redis.executePipelined((RedisCallback<Object>) connection -> {
            connection.geoCommands().geoAdd(geoKey, new Point(lng, lat), member);
            connection.zSetCommands().zAdd(lastSeenKey, nowMs, member);
            return null;
        });

        Set<String> activeOrders = redis.opsForSet().members(riderActiveOrdersKey(riderId));
        if (activeOrders != null && !activeOrders.isEmpty()) {
            String payload = objectMapper.writeValueAsString(Map.of(
                    "type", "location",
                    "rider_id", riderId.toString(),
                    "lat", lat,
                    "lng", lng,
                    "ts", nowMs));
            for (String orderId : activeOrders) {
                String channel = orderEventsChannel(orderId);
                redis.convertAndSend(channel, payload);

                Map<Object, Object> meta = redis.opsForHash().entries("order:meta:" + orderId);
                if (meta != null && meta.containsKey("pickup_lat") && meta.containsKey("delivery_lat")) {
                    OrderStatus status = meta.containsKey("status")
                            ? OrderStatus.valueOf(meta.get("status").toString())
                            : OrderStatus.READY;
                    double pickupLat = Double.parseDouble(meta.get("pickup_lat").toString());
                    double pickupLng = Double.parseDouble(meta.get("pickup_lng").toString());
                    double deliveryLat = Double.parseDouble(meta.get("delivery_lat").toString());
                    double deliveryLng = Double.parseDouble(meta.get("delivery_lng").toString());
                    Double eta = EtaCalculator.computeFromCoords(
                            status, null, pickupLat, pickupLng, deliveryLat, deliveryLng,
                            lat, lng, Instant.ofEpochMilli(nowMs));
                    Map<String, Object> etaMap = new LinkedHashMap<>();
                    etaMap.put("type", "eta");
                    etaMap.put("order_id", orderId);
                    etaMap.put("eta_minutes", eta);
                    etaMap.put("ts", nowMs);
                    redis.convertAndSend(channel, objectMapper.writeValueAsString(etaMap));
                }
            }
        }
    }
}

