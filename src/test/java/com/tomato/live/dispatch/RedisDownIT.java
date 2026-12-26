package com.tomato.live.dispatch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.support.IntegrationTest;
import com.tomato.live.support.TestApi;
import com.tomato.live.support.TestApi.Actor;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/**
 * Redis hung, not stopped: a paused container keeps the TCP connection open but never answers,
 * which is the case that used to block every command for 60 s. An accept of an offer that is
 * already out must still commit, quickly, because Postgres alone decides it.
 */
class RedisDownIT extends IntegrationTest {

    @Test
    void acceptStillWorksQuicklyWhileRedisIsHung() {
        double[] p = TestApi.randomPoint();
        var a = api.actors(1, 1, 1, 1, p);
        Actor rider = a.riders().get(0);
        String orderId = api.readyOrder(a.customers().get(0), a.restaurants().get(0), 90);
        String offerId = api.awaitOffer(rider, orderId);

        pauseRedis();
        try {
            Instant start = Instant.now();
            TestApi.expect(api.accept(rider, offerId), 200);
            assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofSeconds(15));
        } finally {
            unpauseRedis();
        }
        assertThat(jdbc.queryForObject("SELECT rider_id::text FROM orders WHERE id = ?::uuid", String.class, orderId))
                .isEqualTo(rider.id());
        assertThat(jdbc.queryForObject("SELECT status FROM offers WHERE id = ?::uuid", String.class, offerId))
                .isEqualTo("ACCEPTED");
    }
}
