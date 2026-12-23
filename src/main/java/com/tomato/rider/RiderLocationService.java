package com.tomato.rider;

import com.tomato.rider.dto.RiderLocation;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Stores rider locations purely in Redis (never MySQL):
 * - riders:geo       (GEO set: member = riderId, coordinates = lng/lat)
 * - riders:last_seen (ZSET:    member = riderId, score = epoch millis)
 */
@Service
public class RiderLocationService {

    public static final String GEO_KEY = "riders:geo";
    public static final String LAST_SEEN_KEY = "riders:last_seen";

    private final StringRedisTemplate redis;
    private final long offlineMillis;

    public RiderLocationService(
            StringRedisTemplate redis,
            @Value("${app.dispatch.offline-seconds:60}") long offlineSeconds
    ) {
        this.redis = redis;
        this.offlineMillis = offlineSeconds * 1000L;
    }

    public void updateLocation(Long riderId, double lat, double lng) {
        updateLocationAt(riderId, lat, lng, Instant.now().toEpochMilli());
    }

    public void updateLocationAt(Long riderId, double lat, double lng, long epochMillis) {
        String member = String.valueOf(riderId);
        // Redis GEO expects (longitude, latitude)
        redis.opsForGeo().add(GEO_KEY, new Point(lng, lat), member);
        redis.opsForZSet().add(LAST_SEEN_KEY, member, epochMillis);
    }

    /**
     * Returns online rider IDs within radiusKm of (lat, lng), ordered nearest first.
     * Riders silent for >= offlineSeconds are excluded.
     */
    public List<Long> findNearestOnlineRiders(double lat, double lng, double radiusKm) {
        long cutoffMillis = Instant.now().toEpochMilli() - offlineMillis;
        Set<String> onlineMembers = redis.opsForZSet()
                .rangeByScore(LAST_SEEN_KEY, cutoffMillis, Double.POSITIVE_INFINITY);
        if (onlineMembers == null || onlineMembers.isEmpty()) {
            return List.of();
        }

        RedisGeoCommands.GeoSearchCommandArgs args = RedisGeoCommands.GeoSearchCommandArgs
                .newGeoSearchArgs()
                .sortAscending()
                .includeDistance();

        GeoResults<RedisGeoCommands.GeoLocation<String>> results = redis.opsForGeo().search(
                GEO_KEY,
                GeoReference.fromCoordinate(lng, lat),
                new Distance(radiusKm, Metrics.KILOMETERS),
                args
        );
        if (results == null || results.getContent().isEmpty()) {
            return List.of();
        }

        List<Long> riders = new ArrayList<>();
        for (GeoResult<RedisGeoCommands.GeoLocation<String>> entry : results.getContent()) {
            String member = entry.getContent().getName();
            if (onlineMembers.contains(member)) {
                riders.add(Long.parseLong(member));
            }
        }
        return riders;
    }

    /**
     * Reads a rider's latest coordinates from Redis GEO (null if not present).
     */
    public RiderLocation getLocation(Long riderId) {
        List<Point> points = redis.opsForGeo().position(GEO_KEY, String.valueOf(riderId));
        if (points == null || points.isEmpty() || points.get(0) == null) {
            return null;
        }
        Point point = points.get(0);
        // Spring Data Point stores (x = lng, y = lat)
        return new RiderLocation(point.getY(), point.getX());
    }

    public void clearAll() {
        redis.delete(GEO_KEY);
        redis.delete(LAST_SEEN_KEY);
    }
}
