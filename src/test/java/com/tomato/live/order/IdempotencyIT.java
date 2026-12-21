package com.tomato.live.order;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.support.IntegrationTest;
import com.tomato.live.support.TestApi;
import com.tomato.live.support.TestApi.Res;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class IdempotencyIT extends IntegrationTest {

    @Test
    void twentyParallelRequestsWithOneKeyCreateOneOrder() throws Exception {
        var a = api.actors(0, 1, 1, 2, TestApi.randomPoint());
        String key = UUID.randomUUID().toString();
        ExecutorService pool = Executors.newFixedThreadPool(20);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Res>> fs = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            fs.add(pool.submit(() -> {
                go.await();
                return api.createOrder(a.customers().get(0), a.restaurants().get(0), key, 199.5);
            }));
        }
        go.countDown();
        List<Res> results = new ArrayList<>();
        for (Future<Res> f : fs) {
            results.add(f.get());
        }
        pool.shutdown();

        assertThat(results).allSatisfy(r -> assertThat(r.status()).isEqualTo(201));
        Set<String> ids = results.stream().map(r -> r.body().get("id").asString()).collect(Collectors.toSet());
        assertThat(ids).hasSize(1);
        Integer count = jdbc.queryForObject("SELECT count(*)::int FROM orders WHERE customer_id = ?::uuid", Integer.class,
                a.customers().get(0).id());
        assertThat(count).isEqualTo(1);
    }

    @Test
    void sameKeyDifferentBodyIs422AndMissingKeyIs400() {
        var a = api.actors(0, 1, 1, 2, TestApi.randomPoint());
        String key = UUID.randomUUID().toString();
        TestApi.expect(api.createOrder(a.customers().get(0), a.restaurants().get(0), key, 100), 201);

        Res reused = api.createOrder(a.customers().get(0), a.restaurants().get(0), key, 101);
        Res missing = api.createOrder(a.customers().get(0), a.restaurants().get(0), null, 100);

        assertThat(reused.status()).isEqualTo(422);
        assertThat(reused.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(missing.status()).isEqualTo(400);
        assertThat(missing.code()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
    }

    @Test
    void keysAreScopedPerUser() {
        var a = api.actors(0, 1, 2, 2, TestApi.randomPoint());
        String key = "shared-key-" + UUID.randomUUID();
        Res first = api.createOrder(a.customers().get(0), a.restaurants().get(0), key, 100);
        Res second = api.createOrder(a.customers().get(1), a.restaurants().get(0), key, 100);
        assertThat(first.body().get("id").asString()).isNotEqualTo(second.body().get("id").asString());
    }

    @Test
    void orderJsonHasIdStatusTotal() {
        var a = api.actors(0, 1, 1, 2, TestApi.randomPoint());
        Res r = api.createOrder(a.customers().get(0), a.restaurants().get(0), UUID.randomUUID().toString(), 349.99);
        assertThat(r.body().get("id").asString()).isNotBlank();
        assertThat(r.body().get("status").asString()).isEqualTo("PLACED");
        assertThat(r.body().get("total").decimalValue()).isEqualByComparingTo("349.99");
    }
}
