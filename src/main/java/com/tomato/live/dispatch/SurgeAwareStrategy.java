package com.tomato.live.dispatch;

import com.tomato.live.common.Geo;
import com.tomato.live.order.OrderRepository;
import com.tomato.live.order.OrderRow;
import com.tomato.live.rider.RiderRepository;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.HashSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * Bonus: batching and surge-aware assignment, on top of the nearest-rider search.
 *
 * <p><b>Cost.</b> Every candidate is scored by the extra metres driven to serve the new
 * order B (pickup at restaurant rB, drop dB):
 * <ul>
 *   <li>an idle rider (SOLO): rider → rB → dB;</li>
 *   <li>a rider already heading to restaurant rA for order A, not picked up yet (BATCH):
 *       the detour of doing both, {@code d(rA,rB) + min(rB→dA→dB, rB→dB→dA) − d(rA,dA)}.</li>
 * </ul>
 * Lowest cost is offered first. A batch is only considered for a rider carrying exactly one
 * order (two orders per route) whose restaurant is close to rB and whose detour is a small
 * share of B's own trip.
 *
 * <p><b>Surge.</b> The local level from {@link SurgeMonitor} decides whether batching runs at
 * all. At NORMAL (fewer waiting orders than free riders) there is no batching: candidates are
 * offered strictly nearest first, as the brief's M4 says. Batching only starts when it is BUSY:
 * <pre>
 *   level    max restaurant gap   max detour / B trip   idle rider cost ×
 *   NORMAL     (no batching: nearest available rider first)
 *   BUSY           800 m                 50 %                 1.2
 *   SURGE         1500 m                 80 %                 1.5
 * </pre>
 * Under surge a compatible batch therefore wins over sending a free rider across town, so
 * free riders stay available for orders nobody else can take. None of this affects safety:
 * capacity, one rider per order and offer expiry are still enforced in SQL by the worker.
 */
@Component
@Primary
public class SurgeAwareStrategy implements RiderSelectionStrategy {

    record Tuning(double maxRestaurantGapM, double maxDetourShare, double soloPenalty) {
    }

    static final Map<SurgeMonitor.Level, Tuning> TUNING = Map.of(
            SurgeMonitor.Level.BUSY, new Tuning(800, 0.5, 1.2),
            SurgeMonitor.Level.SURGE, new Tuning(1500, 0.8, 1.5));

    private final NearestRiderStrategy nearest;
    private final SurgeMonitor surge;
    private final OrderRepository orders;

    public SurgeAwareStrategy(NearestRiderStrategy nearest, SurgeMonitor surge, OrderRepository orders) {
        this.nearest = nearest;
        this.surge = surge;
        this.orders = orders;
    }

    @Override
    public Ranking rank(OrderRow b, Set<UUID> alreadyTried) {
        SurgeMonitor.Snapshot level = surge.at(b.restaurantLat(), b.restaurantLng());
        NearestRiderStrategy.Tier tier = nearest.search(b.restaurantLat(), b.restaurantLng(), alreadyTried);
        if (tier.candidates().isEmpty()) {
            return new Ranking(List.of(), level);
        }
        if (level.level() == SurgeMonitor.Level.NORMAL) {
            // Quiet times: the brief's rule, nearest available rider first, no batching
            // (owner's decision on QA BUG-03, ADR 0009).
            List<Candidate> nearestFirst = tier.candidates().stream()
                    .sorted(Comparator.comparingDouble(Candidate::distanceMeters))
                    .map(c -> new Candidate(c.riderId(), c.distanceMeters(), Kind.SOLO, null, c.distanceMeters()))
                    .toList();
            return new Ranking(nearestFirst, level);
        }
        Tuning t = TUNING.get(level.level());
        double tripB = Geo.haversineMeters(b.restaurantLat(), b.restaurantLng(), b.dropLat(), b.dropLng());

        // A batch partner can be further away than the nearest free rider (the batch cost does not
        // depend on where the rider is now), so also take every rider whose READY order's
        // restaurant is within the batching gap of B's, wherever they are (round 2 review m5).
        List<Candidate> pool = new ArrayList<>(tier.candidates());
        Map<UUID, RiderRepository.Load> loads = new HashMap<>(tier.loads());
        Set<UUID> wideOnly = new HashSet<>();
        Set<UUID> inTier = pool.stream().map(Candidate::riderId).collect(Collectors.toSet());
        List<UUID> nearbyPartners = orders.findReadyAssignedNear(b.restaurantLat(), b.restaurantLng(),
                        t.maxRestaurantGapM() / 1000.0).stream()
                .filter(a -> !a.id().equals(b.id()) && !inTier.contains(a.riderId()))
                .map(OrderRow::riderId).distinct().toList();
        NearestRiderStrategy.Tier extra = nearest.among(nearbyPartners, b.restaurantLat(), b.restaurantLng(),
                alreadyTried);
        for (Candidate c : extra.candidates()) {
            RiderRepository.Load l = extra.loads().get(c.riderId());
            if (l != null && l.activeOrders() == 1) {
                pool.add(c);
                loads.put(c.riderId(), l);
                wideOnly.add(c.riderId());
            }
        }

        List<UUID> carryingOne = pool.stream().map(Candidate::riderId)
                .filter(id -> {
                    RiderRepository.Load l = loads.get(id);
                    return l != null && l.activeOrders() == 1;
                }).toList();
        Map<UUID, OrderRow> partner = orders.findReadyAssignedTo(carryingOne).stream()
                .filter(a -> !a.id().equals(b.id()))
                .collect(Collectors.toMap(OrderRow::riderId, a -> a, (x, y) -> x));

        List<Candidate> ranked = new ArrayList<>();
        for (Candidate c : pool) {
            OrderRow a = partner.get(c.riderId());
            Double detour = a == null ? null : batchDetour(a, b, t, tripB);
            if (detour != null) {
                ranked.add(new Candidate(c.riderId(), c.distanceMeters(), Kind.BATCH, a.id(), detour));
            } else if (!wideOnly.contains(c.riderId())) { // beyond the tier, only as a batch
                ranked.add(new Candidate(c.riderId(), c.distanceMeters(), Kind.SOLO, null,
                        (c.distanceMeters() + tripB) * t.soloPenalty()));
            }
        }
        ranked.sort(Comparator.comparingDouble(Candidate::costMeters));
        return new Ranking(ranked, level);
    }

    /** Detour in metres if A and B fit on one route under this tuning, else null. */
    static Double batchDetour(OrderRow a, OrderRow b, Tuning t, double tripB) {
        double gap = Geo.haversineMeters(a.restaurantLat(), a.restaurantLng(), b.restaurantLat(), b.restaurantLng());
        if (gap > t.maxRestaurantGapM()) {
            return null;
        }
        double soloA = Geo.haversineMeters(a.restaurantLat(), a.restaurantLng(), a.dropLat(), a.dropLng());
        double rbDa = Geo.haversineMeters(b.restaurantLat(), b.restaurantLng(), a.dropLat(), a.dropLng());
        double rbDb = tripB;
        double daDb = Geo.haversineMeters(a.dropLat(), a.dropLng(), b.dropLat(), b.dropLng());
        double combined = gap + Math.min(rbDa + daDb, rbDb + daDb);
        double detour = Math.max(0, combined - soloA);
        return detour <= t.maxDetourShare() * tripB + gap ? detour : null;
    }
}
