package com.tomato.live.tracking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import org.junit.jupiter.api.Test;

class EtaCalculatorTest {

    final EtaCalculator eta = new EtaCalculator(18); // 5 m/s city speed

    @Test
    void afterPickupOnlyRiderToCustomerCounts() {
        // ~1.11 km due north, ×1.3 road factor = ~1445 m at 5 m/s ≈ 289 s
        var e = eta.compute(12.0, 77.0, true, 50, 50, 12.01, 77.0, null);
        assertThat(e.remainingMeters()).isCloseTo(1445, within(5.0));
        assertThat(e.etaSeconds()).isCloseTo(289L, within(2L));
        assertThat(e.speedSource()).isEqualTo("city_average");
    }

    @Test
    void beforePickupRouteGoesViaTheRestaurant() {
        var direct = eta.compute(12.0, 77.0, true, 12.01, 77.0, 12.02, 77.0, null);
        var viaRestaurant = eta.compute(12.0, 77.0, false, 12.01, 77.0, 12.02, 77.0, null);
        assertThat(viaRestaurant.remainingMeters()).isCloseTo(direct.remainingMeters(), within(5.0));
        var detour = eta.compute(12.0, 77.0, false, 11.99, 77.0, 12.01, 77.0, null);
        assertThat(detour.remainingMeters()).isGreaterThan(direct.remainingMeters());
    }

    @Test
    void usesRollingSpeedWhenMovingAndFallsBackWhenStopped() {
        var moving = eta.compute(12.0, 77.0, true, 0, 0, 12.01, 77.0, 10.0);
        var stopped = eta.compute(12.0, 77.0, true, 0, 0, 12.01, 77.0, 0.2);
        var crazy = eta.compute(12.0, 77.0, true, 0, 0, 12.01, 77.0, 90.0);
        assertThat(moving.speedSource()).isEqualTo("rolling");
        assertThat(moving.etaSeconds()).isLessThan(stopped.etaSeconds());
        assertThat(stopped.speedSource()).isEqualTo("slow_floor");
        assertThat(stopped.speedMps()).isEqualTo(3.0); // 60% of the 5 m/s city speed
        assertThat(crazy.speedMps()).isEqualTo(EtaCalculator.MAX_SPEED_MPS);
    }

    @Test
    void arrivedMeansZero() {
        assertThat(eta.compute(12.0, 77.0, true, 0, 0, 12.0, 77.0, 5.0).etaSeconds()).isZero();
    }

    @Test
    void singleLegRouteEqualsCompute() {
        var id = java.util.UUID.randomUUID();
        var route = eta.computeRoute(12.0, 77.0,
                java.util.List.of(new EtaCalculator.Leg(id, false, 12.01, 77.0, 12.02, 77.0)), null);
        assertThat(route.get(id)).isEqualTo(eta.compute(12.0, 77.0, false, 12.01, 77.0, 12.02, 77.0, null));
    }

    /** Round 2 review m4: the order dropped second must include the first drop. */
    @Test
    void batchedSecondDropIncludesTheFirst() {
        var near = java.util.UUID.randomUUID();
        var far = java.util.UUID.randomUUID();
        // both picked up; drops 1.1 km and 2.2 km due north of the rider
        var route = eta.computeRoute(12.0, 77.0, java.util.List.of(
                new EtaCalculator.Leg(far, true, 0, 0, 12.02, 77.0),
                new EtaCalculator.Leg(near, true, 0, 0, 12.01, 77.0)), null);
        assertThat(route.get(near).remainingMeters()).isCloseTo(1445, within(5.0));
        assertThat(route.get(far).remainingMeters()).isCloseTo(2890, within(10.0));
        assertThat(route.get(far).etaSeconds()).isGreaterThan(route.get(near).etaSeconds());
    }

    @Test
    void pickupAlwaysComesBeforeItsDrop() {
        var a = java.util.UUID.randomUUID();
        var b = java.util.UUID.randomUUID();
        // A picked up (drop 1.1 km north); B not picked up yet, restaurant 1.1 km south, drop at the rider
        var route = eta.computeRoute(12.0, 77.0, java.util.List.of(
                new EtaCalculator.Leg(a, true, 0, 0, 12.01, 77.0),
                new EtaCalculator.Leg(b, false, 11.99, 77.0, 12.0, 77.0)), null);
        // B's ETA must cover at least rider -> its restaurant -> its drop (2.2 km raw)
        assertThat(route.get(b).remainingMeters()).isGreaterThanOrEqualTo(2880);
    }

    /** QA BUG-07: as a stopped rider's rolling speed decays, the ETA only rises, smoothly. */
    @Test
    void decayingSpeedNeverMakesTheEtaJumpBack() {
        long previous = 0;
        for (double v = 5.0; v >= 0.05; v *= 0.7) {
            long e = eta.compute(12.0, 77.0, true, 0, 0, 12.01, 77.0, v).etaSeconds();
            assertThat(e).isGreaterThanOrEqualTo(previous);
            previous = e;
        }
        long cityEstimate = eta.compute(12.0, 77.0, true, 0, 0, 12.01, 77.0, null).etaSeconds();
        assertThat(previous).isLessThanOrEqualTo(Math.round(cityEstimate / 0.6) + 1);
    }
}
