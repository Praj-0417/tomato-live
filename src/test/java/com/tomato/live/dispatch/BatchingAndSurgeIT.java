package com.tomato.live.dispatch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.support.IntegrationTest;
import com.tomato.live.support.TestApi;
import com.tomato.live.support.TestApi.Actor;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Bonus features: two orders on one route go to one rider when it is busy; surge level is
 * measured. In quiet times the nearest available rider always wins (owner's decision, QA BUG-03).
 */
class BatchingAndSurgeIT extends IntegrationTest {

    @Test
    void secondOrderOnTheSameRouteIsBatchedOntoTheRiderAlreadyGoingThere() {
        double[] p = TestApi.randomPoint();
        Actor restaurant = register("restaurant", p[0] + 0.001, p[1], null);
        Actor customer = api.actors(0, 0, 1, 2, p).customers().get(0);
        busy(restaurant, customer, 3); // batching only runs when orders outnumber free riders
        Actor busy = register("rider", null, null, 2);
        api.ping(busy, p[0], p[1]);

        // order A: ~3.3 km north; the rider takes it and is heading to the restaurant
        String a = readyOrder(customer, restaurant, p[0] + 0.03, p[1]);
        TestApi.expect(api.accept(busy, api.awaitOffer(busy, a)), 200);

        // an idle rider even closer to the restaurant
        Actor idle = register("rider", null, null, 2);
        api.ping(idle, p[0] + 0.0008, p[1]);

        // order B: same restaurant, drop 200 m past A's drop: one route
        String b = readyOrder(customer, restaurant, p[0] + 0.032, p[1]);
        String offerId = api.awaitOffer(busy, b);

        JsonNode offer = offerFor(busy, offerId);
        assertThat(offer.get("kind").asString()).isEqualTo("BATCH");
        assertThat(offer.get("batched_with").asString()).isEqualTo(a);
        TestApi.expect(api.accept(busy, offerId), 200);
        assertThat(jdbc.queryForObject("SELECT active_orders FROM riders WHERE id = ?::uuid", Integer.class, busy.id()))
                .isEqualTo(2);
    }

    /** Round 2 review m5: the batch partner is outside the first search radius, the idle rider inside. */
    @Test
    void batchPartnerBeyondTheNearestFreeRiderIsStillFound() {
        double[] p = TestApi.randomPoint();
        Actor restaurant = register("restaurant", p[0] + 0.001, p[1], null);
        Actor customer = api.actors(0, 0, 1, 2, p).customers().get(0);
        busy(restaurant, customer, 3); // batching only runs when orders outnumber free riders
        Actor busy = register("rider", null, null, 2);
        api.ping(busy, p[0] - 0.011, p[1]); // ~1.3 km south of the restaurant
        String a = readyOrder(customer, restaurant, p[0] + 0.03, p[1]);
        TestApi.expect(api.accept(busy, api.awaitOffer(busy, a)), 200);

        Actor idle = register("rider", null, null, 2);
        api.ping(idle, p[0] + 0.009, p[1]); // ~0.9 km: inside the first 1 km tier

        String b = readyOrder(customer, restaurant, p[0] + 0.032, p[1]);
        String offerId = api.awaitOffer(busy, b);

        assertThat(offerFor(busy, offerId).get("kind").asString()).isEqualTo("BATCH");
    }

    @Test
    void orderGoingTheOtherWayGoesToAnIdleRiderInstead() {
        double[] p = TestApi.randomPoint();
        Actor restaurant = register("restaurant", p[0] + 0.001, p[1], null);
        Actor customer = api.actors(0, 0, 1, 2, p).customers().get(0);
        busy(restaurant, customer, 3); // batching only runs when orders outnumber free riders
        Actor busy = register("rider", null, null, 2);
        api.ping(busy, p[0], p[1]);
        String a = readyOrder(customer, restaurant, p[0] + 0.03, p[1]);
        TestApi.expect(api.accept(busy, api.awaitOffer(busy, a)), 200);
        Actor idle = register("rider", null, null, 2);
        api.ping(idle, p[0] + 0.004, p[1]); // farther away than the busy rider

        String b = readyOrder(customer, restaurant, p[0] - 0.03, p[1]); // south: opposite direction
        String offerId = api.awaitOffer(idle, b);

        assertThat(offerFor(idle, offerId).get("kind").asString()).isEqualTo("SOLO");
    }

    @Test
    void manyWaitingOrdersAndNoFreeRidersIsSurge() {
        double[] p = TestApi.randomPoint();
        var a = api.actors(0, 1, 1, 2, p);
        for (int i = 0; i < 3; i++) {
            api.readyOrder(a.customers().get(0), a.restaurants().get(0), 100 + i);
        }
        String admin = TestApi.expect(api.post("/api/auth/login",
                Map.of("email", "admin@test.local", "password", "admin-pass-123"), null), 200).body().get("token").asString();

        var r = TestApi.expect(api.get("/api/ops/surge?lat=" + p[0] + "&lng=" + p[1], admin), 200).body();

        assertThat(r.get("level").asString()).isEqualTo("SURGE");
        assertThat(r.get("waiting_orders").asInt()).isGreaterThanOrEqualTo(3);
        assertThat(r.get("free_riders").asInt()).isZero();
        assertThat(api.get("/api/ops/surge?lat=" + p[0] + "&lng=" + p[1], a.customers().get(0).token()).status())
                .isEqualTo(403);
    }

    /** QA BUG-03: with fewer waiting orders than free riders, the nearest rider wins even if a batch fits. */
    @Test
    void inQuietTimesTheNearestFreeRiderWinsOverABatch() {
        double[] p = TestApi.randomPoint();
        Actor restaurant = register("restaurant", p[0] + 0.001, p[1], null);
        Actor customer = api.actors(0, 0, 1, 2, p).customers().get(0);
        Actor carrying = register("rider", null, null, 2);
        api.ping(carrying, p[0], p[1]);
        String a = readyOrder(customer, restaurant, p[0] + 0.03, p[1]);
        TestApi.expect(api.accept(carrying, api.awaitOffer(carrying, a)), 200);
        Actor nearest = register("rider", null, null, 2);
        api.ping(nearest, p[0] + 0.0008, p[1]);

        String b = readyOrder(customer, restaurant, p[0] + 0.032, p[1]); // would batch perfectly with A
        String offerId = api.awaitOffer(nearest, b);

        assertThat(offerFor(nearest, offerId).get("kind").asString()).isEqualTo("SOLO");
    }

    /**
     * Waiting demand near the restaurant without dispatch: orders moved to READY directly in SQL,
     * so they count for the surge level but no worker offers them to our riders.
     */
    private void busy(Actor restaurant, Actor customer, int orders) {
        for (int i = 0; i < orders; i++) {
            var o = TestApi.expect(api.call("POST", "/api/orders", Map.of("restaurant_id", restaurant.id(), "total", 100,
                            "items", List.of(Map.of("name", "Idli", "price", 100, "quantity", 1))),
                    customer.token(), Map.of("Idempotency-Key", UUID.randomUUID().toString())), 201);
            jdbc.update("UPDATE orders SET status = 'READY', payment_status = 'PAID' WHERE id = ?::uuid",
                    o.body().get("id").asString());
        }
    }

    private Actor register(String role, Double lat, Double lng, Integer capacity) {
        Map<String, Object> body = new java.util.HashMap<>(Map.of("name", role, "email",
                role + "-" + UUID.randomUUID() + "@test.local", "password", "password-123", "role", role));
        if (lat != null) {
            body.put("location", Map.of("lat", lat, "lng", lng));
        }
        if (capacity != null) {
            body.put("capacity", capacity);
        }
        var r = TestApi.expect(api.post("/api/auth/register", body, null), 201).body();
        return new Actor(r.get("user_id").asString(), r.get("token").asString());
    }

    private String readyOrder(Actor customer, Actor restaurant, double dropLat, double dropLng) {
        var o = TestApi.expect(api.call("POST", "/api/orders", Map.of("restaurant_id", restaurant.id(), "total", 200,
                        "items", List.of(Map.of("name", "Dosa", "price", 200, "quantity", 1)),
                        "delivery", Map.of("lat", dropLat, "lng", dropLng)),
                customer.token(), Map.of("Idempotency-Key", UUID.randomUUID().toString())), 201);
        String id = o.body().get("id").asString();
        TestApi.expect(api.pay(id, 200, "evt_" + UUID.randomUUID()), 200);
        TestApi.expect(api.status(id, "ACCEPTED", restaurant), 200);
        TestApi.expect(api.status(id, "READY", restaurant), 200);
        return id;
    }

    /** The offer as stored: the rider API shows only the brief's offer_id and order_id. */
    private JsonNode offerFor(Actor rider, String offerId) {
        for (JsonNode o : api.get("/api/riders/" + rider.id() + "/offers", rider.token()).body().get("offers")) {
            if (offerId.equals(o.get("offer_id").asString())) {
                assertThat(o.propertyNames()).containsExactlyInAnyOrder("offer_id", "order_id");
                var row = jdbc.queryForMap("SELECT kind, batched_with::text AS batched_with FROM offers WHERE id = ?::uuid",
                        offerId);
                Map<String, Object> m = new java.util.HashMap<>();
                m.put("kind", row.get("kind"));
                m.put("batched_with", row.get("batched_with"));
                return TestApi.JSON.valueToTree(m);
            }
        }
        throw new AssertionError("offer " + offerId + " not listed");
    }
}
