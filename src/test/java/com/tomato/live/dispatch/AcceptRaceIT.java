package com.tomato.live.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomato.live.support.IntegrationTest;
import com.tomato.live.support.TestApi;
import com.tomato.live.support.TestApi.Actor;
import com.tomato.live.support.TestApi.Res;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

/**
 * The accept transaction under real concurrency (real Postgres, real HTTP). Offers are
 * inserted directly so that each test controls exactly which guard is exercised.
 */
class AcceptRaceIT extends IntegrationTest {

    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.transaction.support.TransactionTemplate tx;

    @Test
    void fiftyParallelAcceptsOfOneOfferProduceExactlyOneWinner() throws Exception {
        var a = api.actors(1, 1, 1, 2, TestApi.randomPoint());
        Actor rider = a.riders().get(0);
        String orderId = readyOrderWithoutDispatch(a.customers().get(0), a.restaurants().get(0));
        UUID offerId = insertOffer(orderId, rider.id(), 30);

        List<Res> results = parallel(50, i -> api.post(
                "/api/riders/" + rider.id() + "/offers/" + offerId + "/accept", null, rider.token()));

        assertThat(results.stream().filter(r -> r.status() == 200)).hasSize(1);
        assertThat(results.stream().filter(r -> r.status() == 409)).hasSize(49);
        assertThat(riderIdOf(orderId)).isEqualTo(rider.id());
        assertThat(activeOrders(rider.id())).isEqualTo(1);
    }

    @Test
    void riderWithCapacityTwoNeverCarriesMoreThanTwo() throws Exception {
        var a = api.actors(1, 1, 1, 2, TestApi.randomPoint());
        Actor rider = a.riders().get(0);
        List<String> orders = new ArrayList<>();
        List<UUID> offers = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            String id = readyOrderWithoutDispatch(a.customers().get(0), a.restaurants().get(0));
            orders.add(id);
            offers.add(insertOffer(id, rider.id(), 30));
        }

        List<Res> results = parallel(5, i -> api.post(
                "/api/riders/" + rider.id() + "/offers/" + offers.get(i) + "/accept", null, rider.token()));

        assertThat(results.stream().filter(r -> r.status() == 200)).hasSize(2);
        assertThat(results.stream().filter(r -> r.status() == 409))
                .hasSize(3)
                .allSatisfy(r -> assertThat(r.code()).isEqualTo("RIDER_AT_CAPACITY"));
        assertThat(activeOrders(rider.id())).isEqualTo(2);
        Integer assigned = jdbc.queryForObject("SELECT count(*)::int FROM orders WHERE rider_id = ?::uuid", Integer.class,
                rider.id());
        assertThat(assigned).isEqualTo(2);
    }

    @Test
    void secondLiveOfferForAnOrderIsRefusedAndOrderGuardStopsALateAccept() {
        var a = api.actors(2, 1, 1, 2, TestApi.randomPoint());
        String orderId = readyOrderWithoutDispatch(a.customers().get(0), a.restaurants().get(0));
        Actor first = a.riders().get(0);
        Actor second = a.riders().get(1);
        UUID offer1 = insertOffer(orderId, first.id(), 30);

        // Layer 1: the schema refuses a second PENDING offer for the same order.
        assertThatThrownBy(() -> insertOffer(orderId, second.id(), 30))
                .isInstanceOf(DataIntegrityViolationException.class);

        TestApi.expect(api.post("/api/riders/" + first.id() + "/offers/" + offer1 + "/accept", null, first.token()), 200);

        // Layer 2: even if a stale PENDING offer existed, accepting it is refused. Here the unique
        // index offers_one_accepted_per_order fires first; the order UPDATE guard is covered below.
        UUID offer2 = insertOffer(orderId, second.id(), 30);
        Res late = api.post("/api/riders/" + second.id() + "/offers/" + offer2 + "/accept", null, second.token());
        assertThat(late.status()).isEqualTo(409);
        assertThat(late.code()).isEqualTo("ORDER_ALREADY_ASSIGNED");
        assertThat(activeOrders(second.id())).isZero();
        assertThat(riderIdOf(orderId)).isEqualTo(first.id());
    }

    @Test
    void orderGuardAloneRefusesAnAlreadyAssignedOrder() {
        var a = api.actors(2, 1, 1, 2, TestApi.randomPoint());
        String orderId = readyOrderWithoutDispatch(a.customers().get(0), a.restaurants().get(0));
        Actor second = a.riders().get(1);
        // order already has a rider, but no ACCEPTED offer row exists, so only the orders UPDATE can stop this
        jdbc.update("UPDATE orders SET rider_id = ?::uuid WHERE id = ?::uuid", a.riders().get(0).id(), orderId);
        UUID offer = insertOffer(orderId, second.id(), 30);

        Res r = api.post("/api/riders/" + second.id() + "/offers/" + offer + "/accept", null, second.token());

        assertThat(r.status()).isEqualTo(409);
        assertThat(r.code()).isEqualTo("ORDER_ALREADY_ASSIGNED");
        assertThat(activeOrders(second.id())).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM offers WHERE id = ?", String.class, offer)).isEqualTo("PENDING");
    }

    @Test
    void acceptAfterExpiryIsRejectedWith409() {
        var a = api.actors(1, 1, 1, 2, TestApi.randomPoint());
        Actor rider = a.riders().get(0);
        String orderId = readyOrderWithoutDispatch(a.customers().get(0), a.restaurants().get(0));
        UUID offerId = insertOffer(orderId, rider.id(), 30);
        jdbc.update("UPDATE offers SET expires_at = now() - interval '1 millisecond' WHERE id = ?", offerId);

        Res r = api.post("/api/riders/" + rider.id() + "/offers/" + offerId + "/accept", null, rider.token());

        assertThat(r.status()).isEqualTo(409);
        assertThat(r.code()).isEqualTo("OFFER_EXPIRED");
        assertThat(riderIdOf(orderId)).isNull();
        assertThat(activeOrders(rider.id())).isZero();
    }

    @Test
    void riderCannotAcceptAnotherRidersOffer() {
        var a = api.actors(2, 1, 1, 2, TestApi.randomPoint());
        String orderId = readyOrderWithoutDispatch(a.customers().get(0), a.restaurants().get(0));
        UUID offerId = insertOffer(orderId, a.riders().get(0).id(), 30);
        Actor thief = a.riders().get(1);

        Res asSelf = api.post("/api/riders/" + thief.id() + "/offers/" + offerId + "/accept", null, thief.token());
        Res asOther = api.post("/api/riders/" + a.riders().get(0).id() + "/offers/" + offerId + "/accept", null, thief.token());

        assertThat(asSelf.status()).isEqualTo(404);
        assertThat(asOther.status()).isEqualTo(403);
    }

    // ------------------------------------------------------------------ helpers

    /** READY order whose dispatch job is closed so the worker does not interfere. */
    private String readyOrderWithoutDispatch(Actor customer, Actor restaurant) {
        String id = api.readyOrder(customer, restaurant, 250);
        // Take the order row lock first: this waits for a worker transaction that may be
        // offering the order right now, instead of deadlocking with it on the offers index.
        tx.executeWithoutResult(s -> {
            jdbc.queryForObject("SELECT id FROM orders WHERE id = ?::uuid FOR UPDATE", Object.class, id);
            jdbc.update("UPDATE dispatch_jobs SET status = 'CANCELLED' WHERE order_id = ?::uuid", id);
            jdbc.update("UPDATE offers SET status = 'CANCELLED' WHERE order_id = ?::uuid AND status = 'PENDING'", id);
        });
        return id;
    }

    private UUID insertOffer(String orderId, String riderId, int ttlSeconds) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO offers (id, order_id, rider_id, status, expires_at)
                VALUES (?, ?::uuid, ?::uuid, 'PENDING', now() + make_interval(secs => ?))""", id, orderId, riderId, ttlSeconds);
        return id;
    }

    private String riderIdOf(String orderId) {
        return jdbc.queryForObject("SELECT rider_id::text FROM orders WHERE id = ?::uuid", String.class, orderId);
    }

    private int activeOrders(String riderId) {
        return jdbc.queryForObject("SELECT active_orders FROM riders WHERE id = ?::uuid", Integer.class, riderId);
    }

    interface Call {
        Res run(int i) throws Exception;
    }

    /** Releases all calls at once with a latch, to maximise overlap. */
    static List<Res> parallel(int n, Call call) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<Res>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                int idx = i;
                futures.add(pool.submit((Callable<Res>) () -> {
                    go.await();
                    return call.run(idx);
                }));
            }
            go.countDown();
            List<Res> out = new ArrayList<>();
            for (Future<Res> f : futures) {
                out.add(f.get());
            }
            return out;
        } finally {
            pool.shutdownNow();
        }
    }
}
