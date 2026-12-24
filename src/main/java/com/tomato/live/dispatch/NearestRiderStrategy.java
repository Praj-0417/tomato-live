package com.tomato.live.dispatch;

import com.tomato.live.common.Geo;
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
public class NearestRiderStrategy {

    /** Riders from the first radius tier that had any, with their current load. */
    public record Tier(List<RiderSelectionStrategy.Candidate> candidates, Map<UUID, RiderRepository.Load> loads,
                       double radiusKm) {
        static final Tier EMPTY = new Tier(List.of(), Map.of(), 0);
    }

    private final RiderPresence presence;
    private final RiderRepository riders;
    private final DispatchProperties props;

    public NearestRiderStrategy(RiderPresence presence, RiderRepository riders, DispatchProperties props) {
        this.presence = presence;
        this.riders = riders;
        this.props = props;
    }

    public Tier search(double lat, double lng, Set<UUID> alreadyTried) {
        List<Double> radii = props.radiiKm();
        for (double radiusKm : radii) {
            Tier tier = at(lat, lng, radiusKm, alreadyTried, radiusKm == radii.get(radii.size() - 1));
            if (!tier.candidates().isEmpty()) {
                return tier;
            }
        }
        return Tier.EMPTY;
    }

    /**
     * Online riders with a free slot within exactly {@code radiusKm}, not yet tried for this order
     * (or, with {@code allowRetry}, the tried ones when nobody else is left).
     */
    public Tier at(double lat, double lng, double radiusKm, Set<UUID> alreadyTried, boolean allowRetry) {
        long now = System.currentTimeMillis();
        long offlineMs = props.offlineAfterSeconds() * 1000L;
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
            return Tier.EMPTY;
        }
        Map<UUID, RiderRepository.Load> loads = new HashMap<>();
        riders.loads(found.keySet()).forEach(l -> loads.put(l.id(), l));
        List<RiderSelectionStrategy.Candidate> fresh = new ArrayList<>();
        List<RiderSelectionStrategy.Candidate> retry = new ArrayList<>();
        found.forEach((id, dist) -> {
            RiderRepository.Load load = loads.get(id);
            if (load == null || !load.hasFreeSlot()) {
                return;
            }
            (alreadyTried.contains(id) ? retry : fresh).add(new RiderSelectionStrategy.Candidate(id, dist));
        });
        if (!fresh.isEmpty()) {
            return new Tier(fresh, loads, radiusKm);
        }
        if (allowRetry && !retry.isEmpty()) {
            return new Tier(retry, loads, radiusKm); // everyone nearby was tried: go round again
        }
        return Tier.EMPTY;
    }

    /** These specific riders, if online with a free slot and not yet tried, with their distance to the point. */
    public Tier among(List<UUID> riderIds, double lat, double lng, Set<UUID> alreadyTried) {
        List<UUID> ids = riderIds.stream().filter(id -> !alreadyTried.contains(id)).toList();
        if (ids.isEmpty()) {
            return Tier.EMPTY;
        }
        Set<UUID> online = presence.onlineAmong(ids, System.currentTimeMillis(), props.offlineAfterSeconds() * 1000L);
        Map<UUID, RiderRepository.Load> loads = new HashMap<>();
        riders.loads(online).forEach(l -> loads.put(l.id(), l));
        List<RiderSelectionStrategy.Candidate> out = new ArrayList<>();
        for (UUID id : online) {
            RiderRepository.Load load = loads.get(id);
            var loc = presence.location(id);
            if (load != null && load.hasFreeSlot() && loc.isPresent()) {
                out.add(new RiderSelectionStrategy.Candidate(id,
                        Geo.haversineMeters(lat, lng, loc.get().lat(), loc.get().lng())));
            }
        }
        return new Tier(out, loads, 0);
    }
}
