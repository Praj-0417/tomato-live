package com.tomato.live.rider;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.stereotype.Component;
import java.util.HashSet;

/**
 * All rider location state lives in Redis; Postgres is not written per ping.
 * <ul>
 *   <li>{@code riders:geo} (GEO set) – current position of every online rider; GEOSEARCH
 *       answers "nearest riders around the restaurant" by scanning only nearby geohash cells</li>
 *   <li>{@code riders:last_seen} (ZSET, score = epoch ms) – lets the sweeper find riders
 *       silent for 60 s with one range query</li>
 *   <li>{@code rider:{id}:loc} (HASH) – last lat/lng/time and rolling speed for ETA</li>
 * </ul>
 */
@Component
public class RiderPresence {

    public static final String GEO_KEY = "riders:geo";
    public static final String LAST_SEEN_KEY = "riders:last_seen";

    public record Location(double lat, double lng, long tsMillis, Double speedMps) {
    }

    public record Nearby(UUID riderId, double distanceMeters) {
    }

    private final StringRedisTemplate redis;

    public RiderPresence(StringRedisTemplate redis) {
        this.redis = redis;
    }

    static String locKey(UUID riderId) {
        return "rider:" + riderId + ":loc";
    }

    public Optional<Location> location(UUID riderId) {
        Map<Object, Object> h = redis.opsForHash().entries(locKey(riderId));
        if (h.isEmpty() || h.get("lat") == null) {
            return Optional.empty();
        }
        Object speed = h.get("speed");
        return Optional.of(new Location(Double.parseDouble((String) h.get("lat")), Double.parseDouble((String) h.get("lng")),
                Long.parseLong((String) h.get("ts")), speed == null ? null : Double.parseDouble((String) speed)));
    }

    public Double lastSeenMillis(UUID riderId) {
        return redis.opsForZSet().score(LAST_SEEN_KEY, riderId.toString());
    }

    /** One pipelined round trip: GEOADD + ZADD + HSET (+EXPIRE). */
    public void record(UUID riderId, double lat, double lng, long nowMillis, Double speedMps) {
        String id = riderId.toString();
        Map<String, String> loc = new HashMap<>();
        loc.put("lat", Double.toString(lat));
        loc.put("lng", Double.toString(lng));
        loc.put("ts", Long.toString(nowMillis));
        if (speedMps != null) {
            loc.put("speed", Double.toString(speedMps));
        }
        redis.executePipelined(new SessionCallback<Object>() {
            @Override
            @SuppressWarnings("unchecked")
            public <K, V> Object execute(RedisOperations<K, V> operations) {
                RedisOperations<String, String> ops = (RedisOperations<String, String>) operations;
                ops.opsForGeo().add(GEO_KEY, new Point(lng, lat), id);
                ops.opsForZSet().add(LAST_SEEN_KEY, id, nowMillis);
                ops.opsForHash().putAll(locKey(riderId), loc);
                ops.expire(locKey(riderId), Duration.ofDays(1));
                return null;
            }
        });
    }

    /** Nearest riders currently in the GEO set, closest first. */
    public List<Nearby> nearest(double lat, double lng, double radiusKm, int limit) {
        var results = redis.opsForGeo().search(GEO_KEY, GeoReference.fromCoordinate(lng, lat),
                new Distance(radiusKm, Metrics.KILOMETERS),
                RedisGeoCommands.GeoSearchCommandArgs.newGeoSearchArgs().includeDistance().sortAscending().limit(limit));
        List<Nearby> out = new ArrayList<>();
        if (results == null) {
            return out;
        }
        for (GeoResult<RedisGeoCommands.GeoLocation<String>> r : results) {
            out.add(new Nearby(UUID.fromString(r.getContent().getName()), r.getDistance().getValue() * 1000));
        }
        return out;
    }

    /**
     * Atomically takes riders silent since {@code cutoffMillis} out of the GEO set and the
     * last-seen ZSET, and returns who was removed. A Lua script, so a rider who pings
     * between "find silent riders" and "remove them" is never wiped while alive (their
     * fresh ZADD lands either before the script, so they are not silent, or after it, so
     * they are re-added). Their last location hash is kept for support and ETA.
     */
    public List<String> removeSilent(long cutoffMillis, int limit) {
        List<String> removed = redis.execute(SWEEP_SCRIPT, List.of(LAST_SEEN_KEY, GEO_KEY),
                Long.toString(cutoffMillis), Integer.toString(limit));
        return removed == null ? List.of() : removed;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static final RedisScript<List<String>> SWEEP_SCRIPT = new DefaultRedisScript(
            """
            local ids = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', ARGV[1], 'LIMIT', 0, tonumber(ARGV[2]))
            if #ids > 0 then
              redis.call('ZREM', KEYS[1], unpack(ids))
              redis.call('ZREM', KEYS[2], unpack(ids))
            end
            return ids
            """, List.class);

    /**
     * The subset of {@code candidates} that pinged within {@code offlineAfterMillis}: one
     * ZMSCORE round trip for the whole list instead of one ZSCORE per rider.
     */
    public Set<UUID> onlineAmong(List<UUID> candidates, long nowMillis, long offlineAfterMillis) {
        if (candidates.isEmpty()) {
            return Set.of();
        }
        List<Double> scores = redis.opsForZSet().score(LAST_SEEN_KEY,
                candidates.stream().map(UUID::toString).toArray());
        Set<UUID> online = new HashSet<>();
        for (int i = 0; i < candidates.size(); i++) {
            Double seen = scores == null ? null : scores.get(i);
            if (seen != null && nowMillis - seen.longValue() <= offlineAfterMillis) {
                online.add(candidates.get(i));
            }
        }
        return online;
    }

}
