package com.tomatolive.tracking;

import com.tomatolive.auth.AuthPrincipal;
import com.tomatolive.auth.Role;
import com.tomatolive.orders.OrderResponse;
import com.tomatolive.orders.OrderService;
import com.tomatolive.riders.RiderLocationService;
import com.tomatolive.shared.ApiException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class TrackingService {

    private final OrderService orderService;
    private final StringRedisTemplate redis;
    private final RedisMessageListenerContainer listenerContainer;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final Set<ActiveStream> activeStreams = ConcurrentHashMap.newKeySet();

    public TrackingService(
            OrderService orderService,
            StringRedisTemplate redis,
            RedisMessageListenerContainer listenerContainer,
            ObjectMapper objectMapper,
            Clock clock) {
        this.orderService = orderService;
        this.redis = redis;
        this.listenerContainer = listenerContainer;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    public SseEmitter subscribe(AuthPrincipal caller, UUID orderId) {
        OrderResponse order = orderService.getOrder(caller, orderId);
        if (caller.role() != Role.ADMIN && !caller.userId().equals(order.customerId())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "Only the order's customer or an admin can track this order");
        }

        SseEmitter emitter = new SseEmitter(0L);
        String channel = RiderLocationService.orderEventsChannel(orderId.toString());

        MessageListener listener = (message, pattern) -> {
            String json = new String(message.getBody(), StandardCharsets.UTF_8);
            try {
                JsonNode node = objectMapper.readTree(json);
                String eventName = node.has("type") ? node.get("type").asText() : "message";
                emitter.send(SseEmitter.event().name(eventName).data(json));
            } catch (Exception e) {
                emitter.completeWithError(e);
            }
        };

        ActiveStream stream = new ActiveStream(emitter, listener);
        activeStreams.add(stream);

        Runnable cleanup = () -> {
            if (activeStreams.remove(stream)) {
                listenerContainer.removeMessageListener(listener);
            }
        };
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        listenerContainer.addMessageListener(listener, new ChannelTopic(channel));

        try {
            Map<String, Object> snapshot = buildSnapshot(order);
            emitter.send(SseEmitter.event()
                    .name("snapshot")
                    .data(objectMapper.writeValueAsString(snapshot)));
        } catch (IOException e) {
            cleanup.run();
            emitter.completeWithError(e);
        }

        return emitter;
    }

    public Double getRiderEtaMinutes(OrderResponse order) {
        if (order.riderId() == null) {
            return EtaCalculator.computeEtaMinutes(order, null, null, clock.instant());
        }
        List<Point> points = redis.opsForGeo()
                .position(RiderLocationService.RIDERS_GEO_KEY, order.riderId().toString());
        if (points == null || points.isEmpty() || points.get(0) == null) {
            return EtaCalculator.computeEtaMinutes(order, null, null, clock.instant());
        }
        Point p = points.get(0);
        return EtaCalculator.computeEtaMinutes(order, p.getY(), p.getX(), clock.instant());
    }

    private Map<String, Object> buildSnapshot(OrderResponse order) {
        Double riderLat = null;
        Double riderLng = null;
        if (order.riderId() != null) {
            List<Point> points = redis.opsForGeo()
                    .position(RiderLocationService.RIDERS_GEO_KEY, order.riderId().toString());
            if (points != null && !points.isEmpty() && points.get(0) != null) {
                riderLat = points.get(0).getY();
                riderLng = points.get(0).getX();
            }
        }
        Double eta = EtaCalculator.computeEtaMinutes(order, riderLat, riderLng, clock.instant());

        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("order_id", order.id().toString());
        snap.put("status", order.status().name());
        snap.put("payment_status", order.paymentStatus().name());
        snap.put("rider_id", order.riderId() == null ? null : order.riderId().toString());
        if (riderLat != null) {
            snap.put("location", Map.of("lat", riderLat, "lng", riderLng));
        } else {
            snap.put("location", null);
        }
        snap.put("eta_minutes", eta);
        return snap;
    }

    @Scheduled(fixedDelay = 15_000)
    public void sendHeartbeats() {
        for (ActiveStream stream : activeStreams) {
            try {
                stream.emitter().send(SseEmitter.event().comment("heartbeat"));
            } catch (Exception e) {
                stream.emitter().completeWithError(e);
            }
        }
    }

    private record ActiveStream(SseEmitter emitter, MessageListener listener) {}
}

