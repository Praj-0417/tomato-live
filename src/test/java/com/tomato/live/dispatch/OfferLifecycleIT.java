package com.tomato.live.dispatch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.support.IntegrationTest;
import com.tomato.live.support.TestApi;
import com.tomato.live.support.TestApi.Actor;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** Reject, cancel of an assigned order, and cancel racing accept. */
class OfferLifecycleIT extends IntegrationTest {

    @Test
    void rejectMovesTheOrderToTheNextRiderRightAway() {
        double[] p = TestApi.randomPoint();
        var a = api.actors(0, 1, 1, 2, p);
        var two = api.actors(2, 0, 0, 2, p).riders();
        api.ping(two.get(0), p[0] + 0.001, p[1]);
        api.ping(two.get(1), p[0] + 0.004, p[1]);
        String orderId = api.readyOrder(a.customers().get(0), a.restaurants().get(0), 90);

        String first = api.awaitOffer(two.get(0), orderId);
        TestApi.expect(api.reject(two.get(0), first), 200);
        assertThat(jdbc.queryForObject("SELECT status FROM offers WHERE id = ?::uuid", String.class, first))
                .isEqualTo("REJECTED");
        // far quicker than the offer TTL: the rejecting rider is skipped, the next one is asked
        assertThat(api.awaitOffer(two.get(1), orderId)).isNotEqualTo(first);
        // a rejected offer cannot be accepted afterwards
        assertThat(api.accept(two.get(0), first).status()).isEqualTo(409);
    }

    @Test
    void cancellingAnAssignedReadyOrderReleasesTheRidersSlot() {
        double[] p = TestApi.randomPoint();
        var a = api.actors(1, 1, 1, 1, p);
        Actor rider = a.riders().get(0);
        String orderId = api.readyOrder(a.customers().get(0), a.restaurants().get(0), 90);
        TestApi.expect(api.accept(rider, api.awaitOffer(rider, orderId)), 200);
        assertThat(activeOrders(rider)).isEqualTo(1);

        TestApi.expect(api.status(orderId, "CANCELLED", a.restaurants().get(0)), 200);

        assertThat(activeOrders(rider)).isZero();
        // capacity 1 is free again: the next order reaches the same rider
        String next = api.readyOrder(a.customers().get(0), a.restaurants().get(0), 95);
        TestApi.expect(api.accept(rider, api.awaitOffer(rider, next)), 200);
    }

    @Test
    void cancelRacingAcceptNeverLeaksCapacity() throws Exception {
        double[] p = TestApi.randomPoint();
        var a = api.actors(1, 1, 1, 3, p);
        Actor rider = a.riders().get(0);
        Actor restaurant = a.restaurants().get(0);
        int accepted = 0;
        int cancelled = 0;
        try (var pool = Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < 10; i++) {
                String orderId = api.readyOrder(a.customers().get(0), restaurant, 100 + i);
                String offerId = api.awaitOffer(rider, orderId);
                CountDownLatch go = new CountDownLatch(1);
                Future<TestApi.Res> acc = pool.submit(() -> {
                    go.await();
                    return api.accept(rider, offerId);
                });
                Future<TestApi.Res> can = pool.submit(() -> {
                    go.await();
                    return api.status(orderId, "CANCELLED", restaurant);
                });
                go.countDown();
                int accStatus = acc.get().status();
                int canStatus = can.get().status();
                assertThat(List.of(200, 409)).contains(accStatus, canStatus);
                String status = jdbc.queryForObject("SELECT status FROM orders WHERE id = ?::uuid", String.class, orderId);
                if ("CANCELLED".equals(status)) {
                    cancelled++;
                } else {
                    accepted++;
                    // accept won and cancel lost: finish the order so the next round starts clean
                    TestApi.expect(api.status(orderId, "PICKED_UP", rider), 200);
                    TestApi.expect(api.status(orderId, "DELIVERED", rider), 200);
                }
                // whoever won, the counter matches the orders the rider really carries
                assertThat(activeOrders(rider)).isEqualTo(carried(rider));
            }
        }
        assertThat(accepted + cancelled).isEqualTo(10);
        assertThat(activeOrders(rider)).isZero();
    }

    private int activeOrders(Actor rider) {
        return jdbc.queryForObject("SELECT active_orders FROM riders WHERE id = ?::uuid", Integer.class, rider.id());
    }

    private int carried(Actor rider) {
        return jdbc.queryForObject("SELECT count(*) FROM orders WHERE rider_id = ?::uuid AND status IN ('READY', 'PICKED_UP')",
                Integer.class, rider.id());
    }
}
