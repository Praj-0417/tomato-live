package com.tomato.live.location;

import com.tomato.live.rider.RiderPresence;
import com.tomato.live.auth.CurrentUser;
import com.tomato.live.auth.Role;
import com.tomato.live.common.ApiException;
import com.tomato.live.common.Geo;
import com.tomato.live.rider.RiderRepository;
import com.tomato.live.location.LocationDtos.PingRequest;
import com.tomato.live.location.LocationDtos.PingResponse;
import com.tomato.live.tracking.EtaCalculator;
import com.tomato.live.tracking.TrackingState;
import com.tomato.live.order.OrderRepository;
import com.tomato.live.order.OrderRow;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.tomato.live.rider.RiderCameOnline;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

/**
 * Location ingestion: the hottest write path (every rider, every 5 s).
 *
 * <p>Per ping: three small Redis reads (previous location, last-seen, carried orders),
 * one pipelined write (GEOADD, ZADD, HSET, EXPIRE) and one PUBLISH per order the rider
 * is carrying. Postgres is touched only when the rider comes back online after being
 * silent. Tracking fan-out goes through Redis
 * pub/sub to whichever instance holds the customer's SSE connection.
 */
@Service
public class LocationService {

    static final double SPEED_EMA_ALPHA = 0.3;

    private static final Logger log = LoggerFactory.getLogger(LocationService.class);

    private final RiderPresence presence;
    private final RiderRepository riders;
    private final OrderRepository orders;
    private final ApplicationEventPublisher events;
    private final TrackingState tracking;
    private final EtaCalculator eta;
    private final long offlineAfterMillis;

    public LocationService(RiderPresence presence, RiderRepository riders, OrderRepository orders, TrackingState tracking,
                           EtaCalculator eta, ApplicationEventPublisher events, @Value("${app.location.offline-after-seconds:60}") long offlineAfterSeconds) {
        this.presence = presence;
        this.riders = riders;
        this.orders = orders;
        this.events = events;
        this.tracking = tracking;
        this.eta = eta;
        this.offlineAfterMillis = offlineAfterSeconds * 1000;
    }

    public PingResponse ping(CurrentUser me, UUID riderId, PingRequest req) {
        if (!me.is(Role.RIDER) || !me.id().equals(riderId)) {
            throw ApiException.forbidden("Riders can only report their own location");
        }
        long now = System.currentTimeMillis();
        var previous = presence.location(riderId);
        Double lastSeen = presence.lastSeenMillis(riderId);

        Double speed = rollingSpeed(previous.orElse(null), req, now);
        presence.record(riderId, req.lat(), req.lng(), now, speed);

        if (lastSeen == null || now - lastSeen.longValue() > offlineAfterMillis) {
            riders.markOnline(riderId); // rare: only on offline → online
            events.publishEvent(new RiderCameOnline(riderId));
        }

        Set<String> carried = tracking.ordersOfRider(riderId);
        if ((carried == null || carried.isEmpty()) && tracking.reconcileDue(riderId)) {
            carried = rebuildProjection(riderId);
        }
        // every carried order's track first, so a batched rider's ETAs follow one shared route
        Map<UUID, Map<Object, Object>> tracks = new LinkedHashMap<>();
        if (carried != null) {
            for (String orderId : carried) {
                UUID id = UUID.fromString(orderId);
                track(id, riderId).ifPresent(t -> tracks.put(id, t));
            }
        }
        List<EtaCalculator.Leg> legs = tracks.entrySet().stream()
                .map(en -> new EtaCalculator.Leg(en.getKey(), "PICKED_UP".equals(en.getValue().get("status")),
                        d(en.getValue(), "r_lat"), d(en.getValue(), "r_lng"), d(en.getValue(), "d_lat"),
                        d(en.getValue(), "d_lng")))
                .toList();
        Map<UUID, EtaCalculator.Eta> etas = legs.isEmpty() ? Map.of()
                : eta.computeRoute(req.lat(), req.lng(), legs, speed);
        tracks.forEach((id, t) -> publishLocation(id, riderId, t, etas.get(id), req.lat(), req.lng(), now));
        return new PingResponse(riderId, true, speed, tracks.size());
    }

    /** The Redis set of carried orders is empty; Postgres is the truth, so check it. */
    private Set<String> rebuildProjection(UUID riderId) {
        List<OrderRow> active = orders.findActiveForRider(riderId);
        if (active.isEmpty()) {
            return Set.of();
        }
        active.forEach(tracking::restore);
        log.error("Tracking projection for rider {} was missing; rebuilt orders {} from Postgres", riderId,
                active.stream().map(OrderRow::id).toList());
        return active.stream().map(o -> o.id().toString()).collect(Collectors.toSet());
    }

    /** The order's tracking hash, rebuilt from Postgres if lost; empty if the order is no longer this rider's. */
    private Optional<Map<Object, Object>> track(UUID orderId, UUID riderId) {
        Map<Object, Object> t = tracking.orderTrack(orderId);
        if (t.isEmpty()) {
            // the track hash was lost: rebuild it from Postgres, or drop an order that is no longer ours
            var row = orders.find(orderId)
                    .filter(o -> riderId.equals(o.riderId()) && !o.status().isTerminal());
            if (row.isEmpty()) {
                tracking.forget(riderId, orderId);
                return Optional.empty();
            }
            tracking.restore(row.get());
            log.error("Tracking hash for order {} was missing; rebuilt from Postgres", orderId);
            t = tracking.orderTrack(orderId);
        }
        return Optional.of(t);
    }

    private void publishLocation(UUID orderId, UUID riderId, Map<Object, Object> t, EtaCalculator.Eta e,
                                 double lat, double lng, long now) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "location");
        event.put("order_id", orderId);
        event.put("rider_id", riderId);
        event.put("status", t.get("status"));
        event.put("lat", lat);
        event.put("lng", lng);
        event.put("eta_seconds", e.etaSeconds());
        event.put("remaining_meters", e.remainingMeters());
        event.put("speed_mps", e.speedMps());
        event.put("speed_source", e.speedSource());
        event.put("ts", now);
        tracking.publish(orderId, event);
    }

    /**
     * Rolling speed: the client's speed if sent, else distance/time since the previous
     * ping, smoothed with an EMA so one GPS jump does not swing the ETA.
     */
    static Double rollingSpeed(RiderPresence.Location prev, PingRequest req, long now) {
        Double instant = req.speedMps();
        if (instant == null && prev != null) {
            double dtSec = (now - prev.tsMillis()) / 1000.0;
            if (dtSec >= 1 && dtSec <= 120) {
                instant = Geo.haversineMeters(prev.lat(), prev.lng(), req.lat(), req.lng()) / dtSec;
            }
        }
        if (instant == null) {
            return prev == null ? null : prev.speedMps();
        }
        instant = Math.min(instant, 40.0); // > 144 km/h is GPS noise for a delivery bike
        if (prev == null || prev.speedMps() == null) {
            return round(instant);
        }
        return round(SPEED_EMA_ALPHA * instant + (1 - SPEED_EMA_ALPHA) * prev.speedMps());
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }

    private static double d(Map<Object, Object> m, String k) {
        return Double.parseDouble((String) m.get(k));
    }
}
