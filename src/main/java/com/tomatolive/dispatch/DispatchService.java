package com.tomatolive.dispatch;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomatolive.auth.AuthPrincipal;
import com.tomatolive.auth.Role;
import com.tomatolive.orders.OrderStatus;
import com.tomatolive.riders.RiderLocationService;
import com.tomatolive.shared.ApiException;
import java.time.Clock;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class DispatchService {

    private final JdbcClient jdbc;
    private final TransactionTemplate txTemplate;
    private final StringRedisTemplate redis;
    private final DispatchQueue dispatchQueue;
    private final Clock clock;
    private final double dispatchRadiusKm;
    private final long offerTimeoutMs;
    private final long offlineTimeoutMs;

    public DispatchService(
            JdbcClient jdbc,
            PlatformTransactionManager txManager,
            StringRedisTemplate redis,
            DispatchQueue dispatchQueue,
            Clock clock,
            @Value("${dispatch-radius-km:5}") double dispatchRadiusKm,
            @Value("${offer-timeout-ms:30000}") long offerTimeoutMs,
            @Value("${rider.offline-timeout-ms:60000}") long offlineTimeoutMs) {
        this.jdbc = jdbc;
        this.txTemplate = new TransactionTemplate(txManager);
        this.redis = redis;
        this.dispatchQueue = dispatchQueue;
        this.clock = clock;
        this.dispatchRadiusKm = dispatchRadiusKm;
        this.offerTimeoutMs = offerTimeoutMs;
        this.offlineTimeoutMs = offlineTimeoutMs;
    }

    public record OfferSummary(
            @JsonProperty("offer_id") UUID offerId,
            @JsonProperty("order_id") UUID orderId) {}

    public record OffersResponse(List<OfferSummary> offers) {}

    public record AcceptOfferResponse(
            boolean ok,
            @JsonProperty("offer_id") UUID offerId,
            @JsonProperty("order_id") UUID orderId,
            @JsonProperty("rider_id") UUID riderId) {}

    public OffersResponse listPendingOffers(AuthPrincipal caller, UUID riderId) {
        if (caller.role() != Role.RIDER || !caller.userId().equals(riderId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Riders can only view their own offers");
        }
        List<OfferSummary> offers = jdbc.sql("""
                SELECT id, order_id
                FROM dispatch_offers
                WHERE rider_id = :riderId
                  AND status = 'PENDING'
                  AND expires_at > clock_timestamp()
                ORDER BY created_at DESC
                """)
                .param("riderId", riderId)
                .query((rs, n) -> new OfferSummary(
                        UUID.fromString(rs.getString("id")),
                        UUID.fromString(rs.getString("order_id"))))
                .list();
        return new OffersResponse(offers);
    }

    public AcceptOfferResponse acceptOffer(AuthPrincipal caller, UUID riderId, UUID offerId) {
        if (caller.role() != Role.RIDER || !caller.userId().equals(riderId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Riders can only accept their own offers");
        }

        return txTemplate.execute(txStatus -> {
            // Lock order first, then offer, then rider (strict lock order prevents deadlocks).
            OrderMeta order = jdbc.sql("""
                    SELECT o.id, o.status, o.rider_id, o.pickup_lat, o.pickup_lng, o.delivery_lat, o.delivery_lng
                    FROM orders o
                    JOIN dispatch_offers d ON d.order_id = o.id
                    WHERE d.id = :offerId
                    FOR UPDATE OF o
                    """)
                    .param("offerId", offerId)
                    .query((rs, n) -> new OrderMeta(
                            UUID.fromString(rs.getString("id")),
                            OrderStatus.valueOf(rs.getString("status")),
                            rs.getString("rider_id") == null ? null : UUID.fromString(rs.getString("rider_id")),
                            rs.getDouble("pickup_lat"),
                            rs.getDouble("pickup_lng"),
                            rs.getDouble("delivery_lat"),
                            rs.getDouble("delivery_lng")))
                    .optional()
                    .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "Offer not found"));

            OfferLockRow offer = jdbc.sql("""
                    SELECT id, order_id, rider_id, status, (expires_at > clock_timestamp()) AS not_expired
                    FROM dispatch_offers
                    WHERE id = :offerId
                    FOR UPDATE
                    """)
                    .param("offerId", offerId)
                    .query((rs, n) -> new OfferLockRow(
                            UUID.fromString(rs.getString("id")),
                            UUID.fromString(rs.getString("order_id")),
                            UUID.fromString(rs.getString("rider_id")),
                            rs.getString("status"),
                            rs.getBoolean("not_expired")))
                    .single();

            if (!offer.riderId().equals(riderId)) {
                throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Offer belongs to another rider");
            }

            if ("ACCEPTED".equals(offer.status()) && riderId.equals(order.riderId())) {
                return new AcceptOfferResponse(true, offerId, order.id(), riderId);
            }

            if ("EXPIRED".equals(offer.status()) || ("PENDING".equals(offer.status()) && !offer.notExpired())) {
                throw new ApiException(HttpStatus.CONFLICT, "OFFER_EXPIRED", "Offer has expired");
            }

            if (!"PENDING".equals(offer.status())) {
                throw new ApiException(HttpStatus.CONFLICT, "OFFER_NOT_AVAILABLE", "Offer is no longer pending");
            }

            if (order.status() != OrderStatus.READY || order.riderId() != null) {
                throw new ApiException(HttpStatus.CONFLICT, "ORDER_ALREADY_ASSIGNED", "Order is already assigned");
            }

            int updatedRider = jdbc.sql("""
                    UPDATE riders
                    SET active_count = active_count + 1
                    WHERE id = :riderId AND active_count < capacity
                    """)
                    .param("riderId", riderId)
                    .update();
            if (updatedRider == 0) {
                throw new ApiException(HttpStatus.CONFLICT, "RIDER_AT_CAPACITY", "Rider is at capacity");
            }

            jdbc.sql("""
                    UPDATE orders
                    SET rider_id = :riderId, updated_at = now()
                    WHERE id = :orderId
                    """)
                    .param("riderId", riderId)
                    .param("orderId", order.id())
                    .update();

            jdbc.sql("""
                    UPDATE dispatch_offers
                    SET status = 'ACCEPTED', updated_at = now()
                    WHERE id = :offerId
                    """)
                    .param("offerId", offerId)
                    .update();

            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    dispatchQueue.markOrderAssignedOrDone(order.id());
                    redis.opsForSet().add(RiderLocationService.riderActiveOrdersKey(riderId), order.id().toString());
                    Map<String, String> meta = new HashMap<>();
                    meta.put("status", order.status().name());
                    meta.put("pickup_lat", String.valueOf(order.pickupLat()));
                    meta.put("pickup_lng", String.valueOf(order.pickupLng()));
                    meta.put("delivery_lat", String.valueOf(order.deliveryLat()));
                    meta.put("delivery_lng", String.valueOf(order.deliveryLng()));
                    meta.put("rider_id", riderId.toString());
                    redis.opsForHash().putAll("order:meta:" + order.id(), meta);
                }
            });

            return new AcceptOfferResponse(true, offerId, order.id(), riderId);
        });
    }

    public void processDispatch(UUID orderId) {
        OrderDispatchRow order = jdbc.sql("""
                SELECT id, status, rider_id, pickup_lat, pickup_lng
                FROM orders
                WHERE id = :id
                """)
                .param("id", orderId)
                .query((rs, n) -> new OrderDispatchRow(
                        UUID.fromString(rs.getString("id")),
                        OrderStatus.valueOf(rs.getString("status")),
                        rs.getString("rider_id") == null ? null : UUID.fromString(rs.getString("rider_id")),
                        rs.getDouble("pickup_lat"),
                        rs.getDouble("pickup_lng")))
                .optional()
                .orElse(null);

        if (order == null || order.status() != OrderStatus.READY || order.riderId() != null) {
            dispatchQueue.markOrderAssignedOrDone(orderId);
            return;
        }

        // Check if an unexpired PENDING offer already exists
        boolean hasPending = jdbc.sql("""
                SELECT 1 FROM dispatch_offers
                WHERE order_id = :orderId AND status = 'PENDING' AND expires_at > clock_timestamp()
                """)
                .param("orderId", orderId)
                .query(Integer.class)
                .optional()
                .isPresent();
        if (hasPending) {
            return;
        }

        // Find nearest online riders from Redis GEO
        GeoResults<RedisGeoCommands.GeoLocation<String>> geoResults = redis.opsForGeo().search(
                RiderLocationService.RIDERS_GEO_KEY,
                GeoReference.fromCoordinate(new Point(order.pickupLng(), order.pickupLat())),
                new Distance(dispatchRadiusKm, Metrics.KILOMETERS),
                RedisGeoCommands.GeoSearchCommandArgs.newGeoSearchArgs().sortAscending().limit(50));

        if (geoResults == null || geoResults.getContent().isEmpty()) {
            dispatchQueue.enqueueDispatch(orderId, 4000);
            return;
        }

        long cutoff = clock.millis() - offlineTimeoutMs;
        List<UUID> nearbyOnline = geoResults.getContent().stream()
                .map(GeoResult::getContent)
                .map(RedisGeoCommands.GeoLocation::getName)
                .filter(idStr -> {
                    Double lastSeen = redis.opsForZSet().score(RiderLocationService.RIDERS_LASTSEEN_KEY, idStr);
                    return lastSeen != null && lastSeen >= cutoff;
                })
                .map(UUID::fromString)
                .toList();

        if (nearbyOnline.isEmpty()) {
            dispatchQueue.enqueueDispatch(orderId, 4000);
            return;
        }

        // Determine current round and riders already offered in that round
        Integer maxRound = jdbc.sql("SELECT COALESCE(MAX(round), 1) FROM dispatch_offers WHERE order_id = :orderId")
                .param("orderId", orderId)
                .query(Integer.class)
                .single();
        int round = maxRound != null ? maxRound : 1;

        Set<UUID> triedInRound = new HashSet<>(jdbc.sql("""
                SELECT rider_id FROM dispatch_offers WHERE order_id = :orderId AND round = :round
                """)
                .param("orderId", orderId)
                .param("round", round)
                .query((rs, n) -> UUID.fromString(rs.getString("rider_id")))
                .list());

        List<UUID> candidates = nearbyOnline.stream()
                .filter(r -> !triedInRound.contains(r))
                .toList();

        if (candidates.isEmpty()) {
            // Everyone nearby has been tried in this round; start a new round after a short delay.
            round = round + 1;
            candidates = nearbyOnline;
        }

        final int offerRound = round;
        for (UUID candidateRiderId : candidates) {
            UUID createdOfferId = tryCreateOffer(orderId, candidateRiderId, offerRound);
            if (createdOfferId != null) {
                dispatchQueue.enqueueExpiry(createdOfferId, orderId, offerTimeoutMs);
                return;
            }
        }

        // No candidate had capacity or lock was contended; retry in 4s.
        dispatchQueue.enqueueDispatch(orderId, 4000);
    }

    private UUID tryCreateOffer(UUID orderId, UUID riderId, int round) {
        return txTemplate.execute(txStatus -> {
            var orderRow = jdbc.sql("SELECT status, rider_id FROM orders WHERE id = :id FOR UPDATE")
                    .param("id", orderId)
                    .query((rs, n) -> new OrderStatePair(
                            OrderStatus.valueOf(rs.getString("status")),
                            rs.getString("rider_id") == null ? null : UUID.fromString(rs.getString("rider_id"))))
                    .optional()
                    .orElse(null);

            if (orderRow == null || orderRow.status() != OrderStatus.READY || orderRow.riderId() != null) {
                return null;
            }

            boolean pendingExists = jdbc.sql("""
                    SELECT 1 FROM dispatch_offers WHERE order_id = :orderId AND status = 'PENDING'
                    """)
                    .param("orderId", orderId)
                    .query(Integer.class)
                    .optional()
                    .isPresent();
            if (pendingExists) {
                return null;
            }

            var riderCap = jdbc.sql("""
                    SELECT capacity, active_count FROM riders WHERE id = :riderId FOR UPDATE SKIP LOCKED
                    """)
                    .param("riderId", riderId)
                    .query((rs, n) -> new RiderCap(rs.getInt("capacity"), rs.getInt("active_count")))
                    .optional()
                    .orElse(null);
            if (riderCap == null) {
                return null;
            }

            Integer unexpiredPending = jdbc.sql("""
                    SELECT COUNT(*) FROM dispatch_offers
                    WHERE rider_id = :riderId AND status = 'PENDING' AND expires_at > clock_timestamp()
                    """)
                    .param("riderId", riderId)
                    .query(Integer.class)
                    .single();
            int pendingCount = unexpiredPending != null ? unexpiredPending : 0;

            if (riderCap.activeCount() + pendingCount >= riderCap.capacity()) {
                return null;
            }

            return jdbc.sql("""
                    INSERT INTO dispatch_offers (order_id, rider_id, status, round, expires_at)
                    VALUES (:orderId, :riderId, 'PENDING', :round, clock_timestamp() + (:timeoutMs * interval '1 millisecond'))
                    RETURNING id
                    """)
                    .param("orderId", orderId)
                    .param("riderId", riderId)
                    .param("round", round)
                    .param("timeoutMs", offerTimeoutMs)
                    .query(UUID.class)
                    .single();
        });
    }

    public void processExpiry(UUID offerId, UUID orderId) {
        Integer expired = txTemplate.execute(txStatus -> jdbc.sql("""
                UPDATE dispatch_offers
                SET status = 'EXPIRED', updated_at = now()
                WHERE id = :offerId AND status = 'PENDING'
                """)
                .param("offerId", offerId)
                .update());

        if (expired != null && expired > 0) {
            dispatchQueue.enqueueDispatch(orderId, 0);
        }
    }

    public void reconcileAwaitingOrders() {
        Set<String> awaiting = redis.opsForSet().members(DispatchQueue.AWAITING_KEY);
        if (awaiting == null || awaiting.isEmpty()) {
            // Zero Postgres queries when there are no active orders!
            return;
        }
        List<UUID> readyUnassigned = jdbc.sql("""
                SELECT o.id
                FROM orders o
                WHERE o.status = 'READY'
                  AND o.rider_id IS NULL
                  AND NOT EXISTS (
                      SELECT 1 FROM dispatch_offers d
                      WHERE d.order_id = o.id AND d.status = 'PENDING' AND d.expires_at > clock_timestamp()
                  )
                """)
                .query((rs, n) -> UUID.fromString(rs.getString("id")))
                .list();

        for (UUID oid : readyUnassigned) {
            dispatchQueue.enqueueDispatch(oid, 0);
        }
    }

    public void recoverOnStartup() {
        List<UUID> readyUnassigned = jdbc.sql("""
                SELECT id FROM orders WHERE status = 'READY' AND rider_id IS NULL
                """)
                .query((rs, n) -> UUID.fromString(rs.getString("id")))
                .list();
        for (UUID oid : readyUnassigned) {
            dispatchQueue.enqueueDispatch(oid, 0);
        }

        List<ActiveOrderRow> activeAssigned = jdbc.sql("""
                SELECT id, rider_id, pickup_lat, pickup_lng, delivery_lat, delivery_lng
                FROM orders
                WHERE rider_id IS NOT NULL AND status IN ('READY', 'PICKED_UP')
                """)
                .query((rs, n) -> new ActiveOrderRow(
                        UUID.fromString(rs.getString("id")),
                        UUID.fromString(rs.getString("rider_id")),
                        rs.getDouble("pickup_lat"),
                        rs.getDouble("pickup_lng"),
                        rs.getDouble("delivery_lat"),
                        rs.getDouble("delivery_lng")))
                .list();

        for (ActiveOrderRow row : activeAssigned) {
            redis.opsForSet().add(RiderLocationService.riderActiveOrdersKey(row.riderId()), row.id().toString());
            redis.opsForHash().putAll("order:meta:" + row.id(), Map.of(
                    "pickup_lat", String.valueOf(row.pickupLat()),
                    "pickup_lng", String.valueOf(row.pickupLng()),
                    "delivery_lat", String.valueOf(row.deliveryLat()),
                    "delivery_lng", String.valueOf(row.deliveryLng()),
                    "rider_id", row.riderId().toString()));
        }
    }

    private record OrderMeta(
            UUID id,
            OrderStatus status,
            UUID riderId,
            double pickupLat,
            double pickupLng,
            double deliveryLat,
            double deliveryLng) {}

    private record OfferLockRow(UUID id, UUID orderId, UUID riderId, String status, boolean notExpired) {}

    private record OrderDispatchRow(UUID id, OrderStatus status, UUID riderId, double pickupLat, double pickupLng) {}

    private record OrderStatePair(OrderStatus status, UUID riderId) {}

    private record RiderCap(int capacity, int activeCount) {}

    private record ActiveOrderRow(
            UUID id, UUID riderId, double pickupLat, double pickupLng, double deliveryLat, double deliveryLng) {}
}

