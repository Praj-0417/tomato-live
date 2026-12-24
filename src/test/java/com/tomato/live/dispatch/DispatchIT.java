package com.tomato.live.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import java.time.Duration;
import static org.awaitility.Awaitility.await;

import com.tomato.live.support.IntegrationTest;
import com.tomato.live.support.TestApi;
import com.tomato.live.support.TestApi.Actor;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class DispatchIT extends IntegrationTest {

    @Autowired
    DispatchWorker worker;

    @Test
    void readyOrderIsOfferedToTheNearestOnlineRider() throws Exception {
        double[] p = TestApi.randomPoint();
        var a = api.actors(0, 1, 1, 2, p);
        // two riders: one ~200 m away, one ~1.5 km away, placed by explicit pings
        var near = api.actors(1, 0, 0, 2, p).riders().get(0);
        var far = api.actors(1, 0, 0, 2, p).riders().get(0);
        ping(near, p[0] + 0.0018, p[1]);
        ping(far, p[0] + 0.0135, p[1]);
        // restaurant at exactly p
        jdbc.update("UPDATE restaurants SET lat = ?, lng = ? WHERE id = ?::uuid", p[0], p[1], a.restaurants().get(0).id());

        String orderId = api.readyOrder(a.customers().get(0), a.restaurants().get(0), 99);

        String riderWithOffer = waitForOfferHolder(orderId, 5_000);
        assertThat(riderWithOffer).isEqualTo(near.id());
    }

    @Test
    void unansweredOfferMovesToTheNextRiderAfterTimeout() throws Exception {
        double[] p = TestApi.randomPoint();
        var a = api.actors(2, 1, 1, 2, p);
        String orderId = api.readyOrder(a.customers().get(0), a.restaurants().get(0), 99);

        String first = waitForOfferHolder(orderId, 5_000);
        // test TTL is 4 s; nobody answers
        String second = await().atMost(Duration.ofSeconds(10)).until(
                () -> jdbc.query("SELECT rider_id::text FROM offers WHERE order_id = ?::uuid AND status = 'PENDING'",
                        (rs, i) -> rs.getString(1), orderId).stream().findFirst().orElse(null),
                r -> r != null && !r.equals(first));
        assertThat(second).isNotNull().isNotEqualTo(first);
        assertThat(jdbc.queryForObject("SELECT status FROM offers WHERE order_id = ?::uuid AND rider_id = ?::uuid",
                String.class, orderId, first)).isEqualTo("EXPIRED");

        // and the first rider's late accept is refused
        String firstOffer = jdbc.queryForObject("SELECT id::text FROM offers WHERE order_id = ?::uuid AND rider_id = ?::uuid",
                String.class, orderId, first);
        Actor firstRider = a.riders().stream().filter(r -> r.id().equals(first)).findFirst().orElseThrow();
        var late = api.post("/api/riders/" + first + "/offers/" + firstOffer + "/accept", null, firstRider.token());
        assertThat(late.status()).isEqualTo(409);
        assertThat(late.code()).isEqualTo("OFFER_EXPIRED");
    }

    @Test
    void offlineRidersAreNotOffered() throws Exception {
        double[] p = TestApi.randomPoint();
        var a = api.actors(1, 1, 1, 2, p);
        // make the rider silent for 2 minutes
        redis().opsForZSet().add("riders:last_seen", a.riders().get(0).id(), System.currentTimeMillis() - 120_000);
        String orderId = api.readyOrder(a.customers().get(0), a.restaurants().get(0), 99);
        // nothing may happen for several worker polls
        await().during(Duration.ofMillis(1500)).atMost(Duration.ofSeconds(3)).until(() -> jdbc.queryForObject(
                "SELECT count(*)::int FROM offers WHERE order_id = ?::uuid", Integer.class, orderId) == 0);
        assertThat(jdbc.queryForObject(
                "SELECT count(*)::int FROM order_events WHERE order_id = ?::uuid AND type = 'NO_RIDER_AVAILABLE'",
                Integer.class, orderId)).isGreaterThanOrEqualTo(1);
    }

    @Test
    void parallelWorkersNeverDoubleOfferOrOverbook() throws Exception {
        double[] p = TestApi.randomPoint();
        var a = api.actors(10, 3, 5, 2, p);
        List<String> orders = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            orders.add(api.readyOrder(a.customers().get(i % 5), a.restaurants().get(i % 3), 50 + i));
        }
        // 8 extra "instances" polling the same queue at the same time as the scheduled worker
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch go = new CountDownLatch(1);
        for (int t = 0; t < 8; t++) {
            pool.submit(() -> {
                go.await();
                for (int k = 0; k < 20; k++) {
                    worker.poll();
                }
                return null;
            });
        }
        go.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();

        // riders accept everything they are offered, in parallel
        for (int round = 0; round < 5; round++) {
            List<Thread> threads = new ArrayList<>();
            for (Actor r : a.riders()) {
                var offers = api.get("/api/riders/" + r.id() + "/offers", r.token()).body().get("offers");
                for (var o : offers) {
                    threads.add(Thread.startVirtualThread(() -> api.post("/api/riders/" + r.id() + "/offers/"
                            + o.get("offer_id").asString() + "/accept", null, r.token())));
                }
            }
            for (Thread t : threads) {
                t.join();
            }
            // next round once the worker has made new offers, or everything is assigned
            String[] riderIds = a.riders().stream().map(Actor::id).toArray(String[]::new);
            await().atMost(Duration.ofSeconds(5)).until(() -> jdbc.queryForObject(
                    "SELECT count(*)::int FROM offers WHERE status = 'PENDING' AND rider_id = ANY (?::uuid[])",
                    Integer.class, (Object) riderIds) > 0
                    || jdbc.queryForObject("SELECT sum(active_orders)::int FROM riders WHERE id = ANY (?::uuid[])",
                    Integer.class, (Object) riderIds) == 20);
        }

        Integer overbooked = jdbc.queryForObject("SELECT count(*)::int FROM riders WHERE active_orders > capacity", Integer.class);
        Integer doubleAccepted = jdbc.queryForObject("""
                SELECT count(*)::int FROM (SELECT order_id FROM offers WHERE status = 'ACCEPTED'
                GROUP BY order_id HAVING count(*) > 1) x""", Integer.class);
        Integer doublePending = jdbc.queryForObject("""
                SELECT count(*)::int FROM (SELECT order_id FROM offers WHERE status = 'PENDING'
                GROUP BY order_id HAVING count(*) > 1) x""", Integer.class);
        Map<String, Object> counters = jdbc.queryForMap("""
                SELECT sum(active_orders)::int AS active,
                       (SELECT count(*)::int FROM orders WHERE id = ANY (?::uuid[]) AND rider_id IS NOT NULL) AS assigned
                FROM riders WHERE id = ANY (?::uuid[])""",
                orders.toArray(new String[0]), a.riders().stream().map(Actor::id).toArray(String[]::new));

        assertThat(overbooked).isZero();
        assertThat(doubleAccepted).isZero();
        assertThat(doublePending).isZero();
        // capacity counters match reality: 10 riders × 2 = 20 slots, all filled
        assertThat(counters.get("active")).isEqualTo(counters.get("assigned"));
        assertThat((Integer) counters.get("assigned")).isEqualTo(20);
    }

    private void ping(Actor rider, double lat, double lng) {
        TestApi.expect(api.post("/api/riders/" + rider.id() + "/location", Map.of("lat", lat, "lng", lng), rider.token()), 200);
    }

    private String waitForOfferHolder(String orderId, long timeoutMs) {
        return await().atMost(Duration.ofMillis(timeoutMs)).until(
                () -> jdbc.query("SELECT rider_id::text FROM offers WHERE order_id = ?::uuid AND status = 'PENDING'",
                        (rs, i) -> rs.getString(1), orderId).stream().findFirst().orElse(null),
                java.util.Objects::nonNull);
    }

    @Autowired
    org.springframework.data.redis.core.StringRedisTemplate redisTemplate;

    private org.springframework.data.redis.core.StringRedisTemplate redis() {
        return redisTemplate;
    }
}
