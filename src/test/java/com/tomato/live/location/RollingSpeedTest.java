package com.tomato.live.location;

import com.tomato.live.rider.RiderPresence;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.tomato.live.location.LocationDtos.PingRequest;
import org.junit.jupiter.api.Test;

class RollingSpeedTest {

    @Test
    void firstPingHasNoSpeed() {
        assertThat(LocationService.rollingSpeed(null, new PingRequest(12.0, 77.0, null, null), 0)).isNull();
    }

    @Test
    void derivesSpeedFromDistanceOverTimeAndSmoothsIt() {
        var prev = new RiderPresence.Location(12.0, 77.0, 0, null);
        // ~55.6 m in 5 s ≈ 11.1 m/s
        Double first = LocationService.rollingSpeed(prev, new PingRequest(12.0005, 77.0, null, null), 5_000);
        assertThat(first).isCloseTo(11.1, within(0.2));
        var prev2 = new RiderPresence.Location(12.0005, 77.0, 5_000, first);
        // standing still for 5 s: EMA pulls it down but not to zero
        Double second = LocationService.rollingSpeed(prev2, new PingRequest(12.0005, 77.0, null, null), 10_000);
        assertThat(second).isCloseTo(0.7 * first, within(0.05));
    }

    @Test
    void clientSpeedWinsAndGpsJumpsAreCapped() {
        assertThat(LocationService.rollingSpeed(null, new PingRequest(12.0, 77.0, 6.0, null), 0)).isEqualTo(6.0);
        var prev = new RiderPresence.Location(12.0, 77.0, 0, null);
        assertThat(LocationService.rollingSpeed(prev, new PingRequest(13.0, 77.0, null, null), 5_000)).isEqualTo(40.0);
    }
}
