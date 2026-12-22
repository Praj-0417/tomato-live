package com.tomato.live.dispatch;

import com.tomato.live.order.OrderRepository;
import com.tomato.live.rider.RiderPresence;
import com.tomato.live.rider.RiderRepository;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * Local demand versus supply around a pickup point: READY orders still waiting for a rider
 * within {@value #RADIUS_KM} km, against online riders with a free slot within the same
 * radius. The ratio becomes a level that tunes assignment (see {@link SurgeAwareStrategy}).
 *
 * <p>Results are cached per ~1 km cell for {@value #CACHE_MS} ms, so a burst of orders from
 * one area costs one Postgres count and one GEOSEARCH, not one per dispatch attempt.
 */
@Component
public class SurgeMonitor {

    static final double RADIUS_KM = 3.0;
    static final long CACHE_MS = 5_000;

    public enum Level { NORMAL, BUSY, SURGE }

    /** @param ratio waiting orders per free rider (demand / max(supply, 1)) */
    public record Snapshot(Level level, int demand, int supply, double ratio) {
        static Snapshot of(int demand, int supply) {
            double ratio = demand / (double) Math.max(supply, 1);
            Level level = (supply == 0 && demand > 0) || ratio >= 2.0 ? Level.SURGE
                    : ratio >= 1.0 ? Level.BUSY : Level.NORMAL;
            return new Snapshot(level, demand, supply, Math.round(ratio * 100) / 100.0);
        }
    }

    private record Cached(Snapshot snapshot, long at) {
    }

    private final OrderRepository orders;
    private final RiderPresence presence;
    private final RiderRepository riders;
    private final DispatchProperties props;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    public SurgeMonitor(OrderRepository orders, RiderPresence presence, RiderRepository riders, DispatchProperties props) {
        this.orders = orders;
        this.presence = presence;
        this.riders = riders;
        this.props = props;
    }

    public Snapshot at(double lat, double lng) {
        String cell = Math.round(lat * 100) + ":" + Math.round(lng * 100);
        long now = System.currentTimeMillis();
        Cached c = cache.get(cell);
        if (c != null && now - c.at() < CACHE_MS) {
            return c.snapshot();
        }
        Snapshot s = compute(lat, lng, now);
        if (cache.size() > 10_000) {
            cache.clear(); // bounded: cells are cheap to recompute
        }
        cache.put(cell, new Cached(s, now));
        return s;
    }

    /** Uncached, for the ops endpoint: always the current numbers. */
    public Snapshot fresh(double lat, double lng) {
        return compute(lat, lng, System.currentTimeMillis());
    }

    Snapshot compute(double lat, double lng, long now) {
        int demand = orders.readyUnassignedNear(lat, lng, RADIUS_KM);
        List<UUID> nearby = presence.nearest(lat, lng, RADIUS_KM, props.searchLimit()).stream()
                .map(RiderPresence.Nearby::riderId).toList();
        var online = presence.onlineAmong(nearby, now, props.offlineAfterSeconds() * 1000L);
        int supply = (int) riders.loads(online).stream().filter(RiderRepository.Load::hasFreeSlot).count();
        return Snapshot.of(demand, supply);
    }
}
