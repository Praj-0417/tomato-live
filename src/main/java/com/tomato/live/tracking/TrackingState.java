package com.tomato.live.tracking;

import com.tomato.live.common.Json;
import com.tomato.live.order.OrderRow;
import com.tomato.live.order.OrderStatus;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import java.time.Duration;

/**
 * Redis projections that let the hot path (a location ping every 5 s per rider)
 * fan out tracking updates without touching Postgres:
 * <ul>
 *   <li>{@code rider:{id}:orders} – set of order ids the rider is carrying</li>
 *   <li>{@code order:{id}:track} – hash with status and the pickup/drop points</li>
 *   <li>channel {@code track:order:{id}} – pub/sub events consumed by the SSE gateway</li>
 * </ul>
 * Written only after a successful commit (see AfterCommit).
 */
@Component
public class TrackingState {

    public static final String CHANNEL_PREFIX = "track:order:";

    private final StringRedisTemplate redis;
    private final Json json;

    public TrackingState(StringRedisTemplate redis, Json json) {
        this.redis = redis;
        this.json = json;
    }

    static String riderOrdersKey(UUID riderId) {
        return "rider:" + riderId + ":orders";
    }

    static String orderTrackKey(UUID orderId) {
        return "order:" + orderId + ":track";
    }

    public void riderAssigned(OrderRow order, UUID riderId) {
        writeProjection(order, riderId);
        publish(order.id(), Map.of("type", "rider_assigned", "order_id", order.id(), "rider_id", riderId,
                "status", order.status()));
    }

    /**
     * Rewrites the projection of an order from its Postgres row. Used when an after-commit
     * write was lost (Redis hiccup, crash right after the accept commit), so tracking heals
     * itself on the rider's next ping instead of staying dark for the whole delivery.
     */
    public void restore(OrderRow order) {
        writeProjection(order, order.riderId());
    }

    /** Forgets an order the rider no longer carries (its terminal cleanup was lost). */
    public void forget(UUID riderId, UUID orderId) {
        redis.opsForSet().remove(riderOrdersKey(riderId), orderId.toString());
        redis.delete(orderTrackKey(orderId));
    }

    /**
     * True at most once per 30 s per rider: rate-limits the Postgres check for a rider whose
     * carried-orders set is empty, so idle riders do not cost a query on every ping.
     */
    public boolean reconcileDue(UUID riderId) {
        return Boolean.TRUE.equals(redis.opsForValue()
                .setIfAbsent("rider:" + riderId + ":reconciled", "1", Duration.ofSeconds(30)));
    }

    private void writeProjection(OrderRow order, UUID riderId) {
        redis.opsForSet().add(riderOrdersKey(riderId), order.id().toString());
        Map<String, String> h = new LinkedHashMap<>();
        h.put("status", order.status().name());
        h.put("rider_id", riderId.toString());
        h.put("r_lat", Double.toString(order.restaurantLat()));
        h.put("r_lng", Double.toString(order.restaurantLng()));
        h.put("d_lat", Double.toString(order.dropLat()));
        h.put("d_lng", Double.toString(order.dropLng()));
        redis.opsForHash().putAll(orderTrackKey(order.id()), h);
    }

    public void statusChanged(UUID orderId, OrderStatus status, UUID riderId) {
        String key = orderTrackKey(orderId);
        if (Boolean.TRUE.equals(redis.hasKey(key))) {
            redis.opsForHash().put(key, "status", status.name());
        }
        if (status.isTerminal()) {
            if (riderId != null) {
                redis.opsForSet().remove(riderOrdersKey(riderId), orderId.toString());
            }
            redis.delete(key);
        }
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "status");
        event.put("order_id", orderId);
        event.put("status", status);
        event.put("rider_id", riderId);
        publish(orderId, event);
    }

    public Set<String> ordersOfRider(UUID riderId) {
        return redis.opsForSet().members(riderOrdersKey(riderId));
    }

    public Map<Object, Object> orderTrack(UUID orderId) {
        return redis.opsForHash().entries(orderTrackKey(orderId));
    }

    public void publish(UUID orderId, Map<String, ?> event) {
        redis.convertAndSend(CHANNEL_PREFIX + orderId, json.write(event));
    }
}
