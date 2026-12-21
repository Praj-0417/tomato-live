package com.tomato.live.location;

import com.tomato.live.auth.CurrentUser;
import com.tomato.live.auth.Role;
import com.tomato.live.common.ApiException;
import com.tomato.live.common.Geo;
import com.tomato.live.dispatch.RiderRepository;
import com.tomato.live.location.LocationDtos.PingRequest;
import com.tomato.live.location.LocationDtos.PingResponse;
import com.tomato.live.tracking.EtaCalculator;
import com.tomato.live.tracking.TrackingState;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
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

    private final RiderPresence presence;
    private final RiderRepository riders;
    private final TrackingState tracking;
    private final EtaCalculator eta;
    private final long offlineAfterMillis;

    public LocationService(RiderPresence presence, RiderRepository riders, TrackingState tracking, EtaCalculator eta,
                           @Value("${app.location.offline-after-seconds:60}") long offlineAfterSeconds) {
        this.presence = presence;
        this.riders = riders;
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
        }

        Set<String> carried = tracking.ordersOfRider(riderId);
        if (carried != null) {
            for (String orderId : carried) {
                publishLocation(UUID.fromString(orderId), riderId, req.lat(), req.lng(), speed, now);
            }
        }
        return new PingResponse(riderId, true, speed, carried == null ? 0 : carried.size());
    }

    /**
     * Any authenticated call from the rider's app (polling offers, accepting) proves the
     * rider is not silent, so it refreshes last-seen at the last known position. Riders
     * that never sent a position stay invisible to dispatch. ADR 0007.
     */
    public void heartbeat(UUID riderId) {
        try {
            var loc = presence.location(riderId);
            if (loc.isEmpty()) {
                return;
            }
            long now = System.currentTimeMillis();
            Double lastSeen = presence.lastSeenMillis(riderId);
            presence.record(riderId, loc.get().lat(), loc.get().lng(), now, loc.get().speedMps(), loc.get().tsMillis());
            if (lastSeen == null || now - lastSeen.longValue() > offlineAfterMillis) {
                riders.markOnline(riderId);
            }
        } catch (RuntimeException e) {
            // a heartbeat must never fail the request it rides on
        }
    }

    private void publishLocation(UUID orderId, UUID riderId, double lat, double lng, Double speed, long now) {
        Map<Object, Object> t = tracking.orderTrack(orderId);
        if (t.isEmpty()) {
            return;
        }
        boolean pickedUp = "PICKED_UP".equals(t.get("status"));
        var e = eta.compute(lat, lng, pickedUp, d(t, "r_lat"), d(t, "r_lng"), d(t, "d_lat"), d(t, "d_lng"), speed);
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
