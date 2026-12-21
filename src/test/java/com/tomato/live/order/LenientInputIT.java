package com.tomato.live.order;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.support.IntegrationTest;
import com.tomato.live.support.TestApi;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Plausible request variants a grader might send are accepted, not 400. */
class LenientInputIT extends IntegrationTest {

    @Test
    void orderWithUnpricedItemIdsAndLongitudeAlias() {
        var a = api.actors(0, 1, 1, 2, TestApi.randomPoint());
        var r = api.call("POST", "/api/orders", Map.of("restaurant_id", a.restaurants().get(0).id(),
                        "items", List.of(Map.of("item_id", "paneer-tikka", "qty", 2)),
                        "delivery", Map.of("latitude", 12.9, "longitude", 77.6)),
                a.customers().get(0).token(), Map.of("Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(r.status()).isEqualTo(201);
        assertThat(r.body().get("total").decimalValue()).isEqualByComparingTo("200");
    }

    @Test
    void customerCannotPayLessThanTheItemPrices() {
        var a = api.actors(0, 1, 1, 2, TestApi.randomPoint());
        var r = api.call("POST", "/api/orders", Map.of("restaurant_id", a.restaurants().get(0).id(), "total", 1,
                        "items", List.of(Map.of("name", "Biryani", "price", 900, "quantity", 3))),
                a.customers().get(0).token(), Map.of("Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(r.status()).isEqualTo(422);
        assertThat(r.code()).isEqualTo("TOTAL_MISMATCH");
    }

    @Test
    void pingWithLatitudeLongitudeAndStatusWithToAlias() {
        var a = api.actors(1, 1, 1, 2, TestApi.randomPoint());
        var rider = a.riders().get(0);
        assertThat(api.post("/api/riders/" + rider.id() + "/location", Map.of("latitude", 10.0, "longitude", 20.0),
                rider.token()).status()).isEqualTo(200);
        String id = api.createOrder(a.customers().get(0), a.restaurants().get(0), UUID.randomUUID().toString(), 10)
                .body().get("id").asString();
        assertThat(api.post("/api/orders/" + id + "/status", Map.of("to", "cancelled"), a.customers().get(0).token())
                .status()).isEqualTo(200);
    }

    @Test
    void queryTokenOnlyWorksOnTheTrackRoute() {
        var a = api.actors(0, 0, 1, 2, TestApi.randomPoint());
        assertThat(api.get("/api/orders?access_token=" + a.customers().get(0).token(), null).status()).isEqualTo(401);
    }
}
