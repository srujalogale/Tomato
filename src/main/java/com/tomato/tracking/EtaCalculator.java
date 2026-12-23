package com.tomato.tracking;

import com.tomato.order.OrderStatus;

/**
 * Straight-line (Haversine) ETA assuming a constant city speed of 25 km/h.
 * - Before PICKED_UP: rider -> restaurant
 * - On/after PICKED_UP: rider -> customer delivery location
 * - Missing coordinates or terminal status: returns null (0 for DELIVERED).
 */
public final class EtaCalculator {

    private static final double EARTH_RADIUS_KM = 6371.0;
    private static final double ASSUMED_SPEED_KMH = 25.0;

    private EtaCalculator() {
    }

    public static Long estimateSeconds(
            OrderStatus status,
            Double riderLat,
            Double riderLng,
            Double restaurantLat,
            Double restaurantLng,
            Double deliveryLat,
            Double deliveryLng
    ) {
        if (status == OrderStatus.DELIVERED) {
            return 0L;
        }
        if (status == OrderStatus.CANCELLED) {
            return null;
        }
        if (riderLat == null || riderLng == null) {
            return null;
        }

        Double targetLat;
        Double targetLng;
        if (status == OrderStatus.PICKED_UP) {
            targetLat = deliveryLat;
            targetLng = deliveryLng;
        } else {
            targetLat = restaurantLat;
            targetLng = restaurantLng;
        }

        if (targetLat == null || targetLng == null) {
            return null;
        }

        double distanceKm = haversineKm(riderLat, riderLng, targetLat, targetLng);
        long seconds = Math.round((distanceKm / ASSUMED_SPEED_KMH) * 3600.0);
        return Math.max(0L, seconds);
    }

    public static double haversineKm(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double rLat1 = Math.toRadians(lat1);
        double rLat2 = Math.toRadians(lat2);

        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(rLat1) * Math.cos(rLat2)
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return EARTH_RADIUS_KM * c;
    }
}
