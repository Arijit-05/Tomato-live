package com.tomatolive.riders;

import com.tomatolive.auth.AuthPrincipal;
import com.tomatolive.auth.Role;
import com.tomatolive.shared.ApiException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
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
                redis.convertAndSend(orderEventsChannel(orderId), payload);
            }
        }
    }
}

