package com.tomato.live.common;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.support.IntegrationTest;
import com.tomato.live.support.TestApi;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** QA BUG-08: inputs that used to reach the database or Redis and fail there are 400s. */
class BadInputIT extends IntegrationTest {

    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.data.redis.core.StringRedisTemplate redis;

    private static void is400(TestApi.Res r) {
        assertThat(r.status()).as(String.valueOf(r.body())).isEqualTo(400);
        assertThat(r.body().path("error").has("code")).isTrue();
    }

    @Test
    void nullItemIs400() {
        var a = api.actors(0, 1, 1, 2, TestApi.randomPoint());
        List<Object> items = new ArrayList<>();
        items.add(null);
        is400(api.call("POST", "/api/orders", new java.util.HashMap<>(Map.of("restaurant_id",
                        a.restaurants().get(0).id(), "total", 50, "items", items)), a.customers().get(0).token(),
                Map.of("Idempotency-Key", UUID.randomUUID().toString())));
    }

    @Test
    void nulCharacterInStringsIs400() {
        var a = api.actors(0, 1, 1, 2, TestApi.randomPoint());
        is400(api.call("POST", "/api/orders", Map.of("restaurant_id", a.restaurants().get(0).id(), "total", 50,
                        "items", List.of(Map.of("name", "Dosa\u0000", "price", 50))), a.customers().get(0).token(),
                Map.of("Idempotency-Key", UUID.randomUUID().toString())));

        String id = api.createOrder(a.customers().get(0), a.restaurants().get(0), UUID.randomUUID().toString(), 50)
                .body().get("id").asString();
        is400(api.post("/api/orders/" + id + "/status", Map.of("status", "CANCELLED", "reason", "x\u0000y"),
                a.customers().get(0).token()));

        is400(api.pay(id, 50, "evt_\u0000" + UUID.randomUUID()));
    }

    @Test
    void hugeWebhookAmountIs400() {
        var a = api.actors(0, 1, 1, 2, TestApi.randomPoint());
        String id = api.createOrder(a.customers().get(0), a.restaurants().get(0), UUID.randomUUID().toString(), 50)
                .body().get("id").asString();
        is400(api.pay(id, new java.math.BigDecimal("1e30"), "evt_" + UUID.randomUUID()));
    }

    @Test
    void latitudeRedisCannotStoreIs400() {
        var a = api.actors(1, 0, 0, 2, TestApi.randomPoint());
        is400(api.ping(a.riders().get(0), 86, 77));
    }

    @Test
    void evalRidersNearThePoleStillLandOnTheMap() {
        var a = api.actors(2, 0, 0, 2, new double[]{85.05, 10});
        for (var r : a.riders()) {
            assertThat(redis.opsForGeo().position("riders:geo", r.id())).hasSize(1).first().isNotNull();
        }
    }
}
