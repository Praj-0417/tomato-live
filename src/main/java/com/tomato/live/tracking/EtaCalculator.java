package com.tomato.live.tracking;

import com.tomato.live.common.Geo;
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

    public double citySpeedMps() {
        return citySpeedMps;
    }
}
