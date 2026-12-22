package com.tomato.live.dispatch;

import com.tomato.live.rider.RiderRepository;
import com.tomato.live.rider.RiderPresence;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Nearest free rider within a radius that expands stepwise (e.g. 1 → 2 → 4 → 8 km).
 *
 * <p>Filters: online (last ping within 60 s, re-checked here, not only by the sweeper),
 * not already offered this order, and a free slot counting pending offers as reserved
 * (ADR 0005). If every nearby rider has already been tried, riders whose earlier offer
 * lapsed are offered again, nearest first, so an order is never stuck forever.
 */
@Component
public class NearestRiderStrategy implements RiderSelectionStrategy {

    private final RiderPresence presence;
    private final RiderRepository riders;
    private final DispatchProperties props;

    public NearestRiderStrategy(RiderPresence presence, RiderRepository riders, DispatchProperties props) {
        this.presence = presence;
        this.riders = riders;
        this.props = props;
    }

    @Override
    public List<Candidate> rank(double lat, double lng, Set<UUID> alreadyTried) {
        long now = System.currentTimeMillis();
        long offlineMs = props.offlineAfterSeconds() * 1000L;
        for (double radiusKm : props.radiiKm()) {
            List<RiderPresence.Nearby> nearby = presence.nearest(lat, lng, radiusKm, props.searchLimit());
            Set<UUID> online = presence.onlineAmong(nearby.stream().map(RiderPresence.Nearby::riderId).toList(),
                    now, offlineMs);
            Map<UUID, Double> found = new LinkedHashMap<>();
            for (RiderPresence.Nearby n : nearby) {
                if (online.contains(n.riderId())) {
                    found.put(n.riderId(), n.distanceMeters());
                }
            }
            if (found.isEmpty()) {
                continue;
            }
            Map<UUID, RiderRepository.Load> loads = new HashMap<>();
            riders.loads(found.keySet()).forEach(l -> loads.put(l.id(), l));
            List<Candidate> fresh = new ArrayList<>();
            List<Candidate> retry = new ArrayList<>();
            found.forEach((id, dist) -> {
                RiderRepository.Load load = loads.get(id);
                if (load == null || !load.hasFreeSlot()) {
                    return;
                }
                (alreadyTried.contains(id) ? retry : fresh).add(new Candidate(id, dist));
            });
            if (!fresh.isEmpty()) {
                return fresh;
            }
            if (radiusKm == props.radiiKm().get(props.radiiKm().size() - 1) && !retry.isEmpty()) {
                return retry; // everyone nearby was tried: go round again
            }
        }
        return List.of();
    }
}
