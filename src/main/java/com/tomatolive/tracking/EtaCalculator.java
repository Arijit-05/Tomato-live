package com.tomatolive.tracking;

import com.tomatolive.orders.OrderResponse;
import com.tomatolive.orders.OrderStatus;
import java.time.Duration;
import java.time.Instant;

public final class EtaCalculator {

    private static final double EARTH_RADIUS_KM = 6371.0;
    private static final double ROAD_FACTOR = 1.3;
    private static final double SPEED_KM_PER_HOUR = 20.0;
    private static final double DEFAULT_PREP_MINUTES = 10.0;

    private EtaCalculator() {}

    public static double haversineKm(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                        * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * EARTH_RADIUS_KM * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    public static double travelMinutes(double straightLineKm) {
        return (straightLineKm * ROAD_FACTOR / SPEED_KM_PER_HOUR) * 60.0;
    }

    public static Double computeEtaMinutes(
            OrderResponse order,
            Double riderLat,
            Double riderLng,
            Instant now) {
        if (order.status() == OrderStatus.DELIVERED) {
            return 0.0;
        }
        if (order.status() == OrderStatus.CANCELLED || riderLat == null || riderLng == null) {
            return null;
        }
        return computeFromCoords(
                order.status(),
                order.acceptedAt(),
                order.pickupLat(),
                order.pickupLng(),
                order.deliveryLat(),
                order.deliveryLng(),
                riderLat,
                riderLng,
                now);
    }

    public static Double computeFromCoords(
            OrderStatus status,
            Instant acceptedAt,
            double pickupLat,
            double pickupLng,
            double deliveryLat,
            double deliveryLng,
            double riderLat,
            double riderLng,
            Instant now) {
        if (status == OrderStatus.DELIVERED) {
            return 0.0;
        }
        if (status == OrderStatus.CANCELLED) {
            return null;
        }
        if (status == OrderStatus.PICKED_UP) {
            double toCust = travelMinutes(haversineKm(riderLat, riderLng, deliveryLat, deliveryLng));
            return round1(toCust);
        }

        double riderToRest = travelMinutes(haversineKm(riderLat, riderLng, pickupLat, pickupLng));
        double restToCust = travelMinutes(haversineKm(pickupLat, pickupLng, deliveryLat, deliveryLng));
        double remainingPrep = remainingPrepMinutes(status, acceptedAt, now);
        return round1(Math.max(riderToRest, remainingPrep) + restToCust);
    }

    private static double remainingPrepMinutes(OrderStatus status, Instant acceptedAt, Instant now) {
        if (status == OrderStatus.READY || status == OrderStatus.PICKED_UP || status == OrderStatus.DELIVERED) {
            return 0.0;
        }
        if (status == OrderStatus.ACCEPTED && acceptedAt != null) {
            double elapsed = Math.max(0.0, Duration.between(acceptedAt, now).toSeconds() / 60.0);
            return Math.max(0.0, DEFAULT_PREP_MINUTES - elapsed);
        }
        return DEFAULT_PREP_MINUTES;
    }

    private static double round1(double val) {
        return Math.round(val * 10.0) / 10.0;
    }
}

