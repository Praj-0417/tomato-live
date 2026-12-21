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
        assertThat(stopped.speedSource()).isEqualTo("city_average");
        assertThat(crazy.speedMps()).isEqualTo(EtaCalculator.MAX_SPEED_MPS);
    }

    @Test
    void arrivedMeansZero() {
        assertThat(eta.compute(12.0, 77.0, true, 0, 0, 12.0, 77.0, 5.0).etaSeconds()).isZero();
    }
}
