package com.tomato.live.tracking;

import com.tomato.live.common.Geo;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * ETA = remaining route distance / speed, recomputed on every rider ping.
 *
 * <p>Distance: haversine × a road factor (streets are not straight lines). Before pickup
 * the route is rider → restaurant → customer; after pickup it is rider → customer.
 * Speed: the rider's rolling (EMA) speed from recent pings, clamped to a sane band;
 * when we have no usable speed (first ping, stopped at a light) we fall back to an
 * average city speed so the ETA does not jump to infinity.
 *
 * <p>Batched rider (two orders): {@link #computeRoute} plans the shortest route through all
 * remaining stops, each pickup before its drop, as the batching strategy assumes (ADR 0009),
 * and each order's ETA is the distance along that route to its own drop. The order dropped
 * second therefore includes the first drop in its ETA.
 */
@Component
public class EtaCalculator {

    public record Eta(long etaSeconds, double remainingMeters, double speedMps, String speedSource) {
    }

    static final double ROAD_FACTOR = 1.3;
    static final double MIN_SPEED_MPS = 1.5;
    static final double MAX_SPEED_MPS = 16.0;

    private final double citySpeedMps;

    public EtaCalculator(@Value("${app.tracking.city-speed-kmh:20}") double citySpeedKmh) {
        this.citySpeedMps = citySpeedKmh / 3.6;
    }

    public Eta compute(double riderLat, double riderLng, boolean pickedUp, double restaurantLat, double restaurantLng,
                       double dropLat, double dropLng, Double rollingSpeedMps) {
        double meters;
        if (pickedUp) {
            meters = Geo.haversineMeters(riderLat, riderLng, dropLat, dropLng);
        } else {
            meters = Geo.haversineMeters(riderLat, riderLng, restaurantLat, restaurantLng)
                    + Geo.haversineMeters(restaurantLat, restaurantLng, dropLat, dropLng);
        }
        meters *= ROAD_FACTOR;
        boolean useRolling = rollingSpeedMps != null && rollingSpeedMps >= MIN_SPEED_MPS;
        double speed = useRolling ? Math.min(rollingSpeedMps, MAX_SPEED_MPS) : citySpeedMps;
        return new Eta(Math.round(meters / speed), Math.round(meters * 10) / 10.0, Math.round(speed * 100) / 100.0,
                useRolling ? "rolling" : "city_average");
    }

    /** One order the rider carries: where it is picked up and dropped, and whether it already was picked up. */
    public record Leg(UUID orderId, boolean pickedUp, double restaurantLat, double restaurantLng,
                      double dropLat, double dropLng) {
    }

    private record Stop(int leg, boolean drop, double lat, double lng) {
    }

    /**
     * ETAs for every order a rider carries, along the shortest route through all remaining
     * stops (every pickup before its own drop). With one leg this equals {@link #compute}.
     */
    public Map<UUID, Eta> computeRoute(double riderLat, double riderLng, List<Leg> legs, Double rollingSpeedMps) {
        if (legs.size() == 1) {
            Leg l = legs.get(0);
            return Map.of(l.orderId(), compute(riderLat, riderLng, l.pickedUp(), l.restaurantLat(), l.restaurantLng(),
                    l.dropLat(), l.dropLng(), rollingSpeedMps));
        }
        List<Stop> stops = new ArrayList<>();
        for (int i = 0; i < legs.size(); i++) {
            Leg l = legs.get(i);
            if (!l.pickedUp()) {
                stops.add(new Stop(i, false, l.restaurantLat(), l.restaurantLng()));
            }
            stops.add(new Stop(i, true, l.dropLat(), l.dropLng()));
        }
        List<Stop> best = new ArrayList<>();
        double[] bestMeters = {Double.MAX_VALUE};
        search(riderLat, riderLng, stops, new ArrayList<>(), new boolean[stops.size()], 0, best, bestMeters);

        boolean useRolling = rollingSpeedMps != null && rollingSpeedMps >= MIN_SPEED_MPS;
        double speed = useRolling ? Math.min(rollingSpeedMps, MAX_SPEED_MPS) : citySpeedMps;
        Map<UUID, Eta> out = new HashMap<>();
        double lat = riderLat;
        double lng = riderLng;
        double meters = 0;
        for (Stop st : best) {
            meters += Geo.haversineMeters(lat, lng, st.lat(), st.lng());
            lat = st.lat();
            lng = st.lng();
            if (st.drop()) {
                double road = meters * ROAD_FACTOR;
                out.put(legs.get(st.leg()).orderId(), new Eta(Math.round(road / speed), Math.round(road * 10) / 10.0,
                        Math.round(speed * 100) / 100.0, useRolling ? "rolling" : "city_average"));
            }
        }
        return out;
    }

    /** Exhaustive search; at most 4 stops (2 orders), so at most 24 orderings. */
    private static void search(double lat, double lng, List<Stop> stops, List<Stop> path, boolean[] used,
                               double meters, List<Stop> best, double[] bestMeters) {
        if (meters >= bestMeters[0]) {
            return;
        }
        if (path.size() == stops.size()) {
            bestMeters[0] = meters;
            best.clear();
            best.addAll(path);
            return;
        }
        for (int i = 0; i < stops.size(); i++) {
            Stop st = stops.get(i);
            if (used[i] || (st.drop() && pickupPending(stops, used, st.leg()))) {
                continue;
            }
            used[i] = true;
            path.add(st);
            search(st.lat(), st.lng(), stops, path, used, meters + Geo.haversineMeters(lat, lng, st.lat(), st.lng()),
                    best, bestMeters);
            path.remove(path.size() - 1);
            used[i] = false;
        }
    }

    private static boolean pickupPending(List<Stop> stops, boolean[] used, int leg) {
        for (int i = 0; i < stops.size(); i++) {
            if (!used[i] && stops.get(i).leg() == leg && !stops.get(i).drop()) {
                return true;
            }
        }
        return false;
    }

    public double citySpeedMps() {
        return citySpeedMps;
    }
}
