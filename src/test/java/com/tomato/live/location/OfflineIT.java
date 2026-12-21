package com.tomato.live.location;

import com.tomato.live.rider.RiderPresence;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.tomato.live.support.IntegrationTest;
import com.tomato.live.support.TestApi;
import com.tomato.live.support.TestApi.Actor;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Brief M3: "riders silent for 60 seconds go offline". Silence is simulated by moving the
 * rider's last ping 61 s into the past, then the real sweeper runs.
 */
class OfflineIT extends IntegrationTest {

    @Autowired StringRedisTemplate redis;
    @Autowired OfflineSweeper sweeper;

    @Test
    void silentRiderIsSweptOfflineAndPollingOffersDoesNotBringThemBack() {
        double[] p = TestApi.randomPoint();
        var a = api.actors(1, 1, 1, 2, p);
        Actor rider = a.riders().get(0);
        makeSilent(rider, 61);

        sweeper.sweep();

        assertThat(pgStatus(rider)).isEqualTo("OFFLINE");
        assertThat(redis.opsForGeo().position(RiderPresence.GEO_KEY, rider.id()).get(0)).isNull();

        // the app keeps polling offers but sends no position: still offline (review M1)
        TestApi.expect(api.get("/api/riders/" + rider.id() + "/offers", rider.token()), 200);
        String orderId = api.readyOrder(a.customers().get(0), a.restaurants().get(0), 120);
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(2)).until(() -> offerCount(orderId) == 0);
        assertThat(pgStatus(rider)).isEqualTo("OFFLINE");

        // a real location ping brings the rider back, and the waiting order reaches them
        TestApi.expect(api.ping(rider, p[0] + 0.001, p[1]), 200);
        assertThat(pgStatus(rider)).isEqualTo("ONLINE");
        assertThat(api.awaitOffer(rider, orderId)).isNotNull();
    }

    @Test
    void riderWhoKeepsPingingStaysOnline() {
        double[] p = TestApi.randomPoint();
        Actor rider = api.actors(1, 0, 0, 2, p).riders().get(0);
        makeSilent(rider, 59);
        sweeper.sweep();
        assertThat(pgStatus(rider)).isEqualTo("ONLINE");
        assertThat(redis.opsForGeo().position(RiderPresence.GEO_KEY, rider.id()).get(0)).isNotNull();
    }

    private void makeSilent(Actor rider, int seconds) {
        redis.opsForZSet().add(RiderPresence.LAST_SEEN_KEY, rider.id(), System.currentTimeMillis() - seconds * 1000L);
    }

    private String pgStatus(Actor rider) {
        return jdbc.queryForObject("SELECT status FROM riders WHERE id = ?::uuid", String.class, rider.id());
    }

    private int offerCount(String orderId) {
        return jdbc.queryForObject("SELECT count(*) FROM offers WHERE order_id = ?::uuid", Integer.class, orderId);
    }
}
