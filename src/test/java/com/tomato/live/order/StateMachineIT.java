package com.tomato.live.order;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.support.IntegrationTest;
import com.tomato.live.support.TestApi;
import com.tomato.live.support.TestApi.Res;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class StateMachineIT extends IntegrationTest {

    @Test
    void restaurantCannotAcceptBeforePayment() {
        var a = api.actors(0, 1, 1, 2, TestApi.randomPoint());
        String id = api.createOrder(a.customers().get(0), a.restaurants().get(0), UUID.randomUUID().toString(), 100)
                .body().get("id").asString();
        Res r = api.status(id, "ACCEPTED", a.restaurants().get(0));
        assertThat(r.status()).isEqualTo(409);
        assertThat(r.code()).isEqualTo("PAYMENT_PENDING");
    }

    @Test
    void illegalTransitionsAre409AndWrongRoleIs403() {
        var a = api.actors(0, 2, 2, 2, TestApi.randomPoint());
        var customer = a.customers().get(0);
        var restaurant = a.restaurants().get(0);
        String id = api.createOrder(customer, restaurant, UUID.randomUUID().toString(), 100).body().get("id").asString();
        TestApi.expect(api.pay(id, 100, "evt_" + UUID.randomUUID()), 200);

        assertThat(api.status(id, "DELIVERED", restaurant).status()).isEqualTo(409);       // skip states
        assertThat(api.status(id, "READY", restaurant).code()).isEqualTo("ILLEGAL_TRANSITION");
        assertThat(api.status(id, "ACCEPTED", customer).status()).isEqualTo(403);         // wrong role
        assertThat(api.status(id, "ACCEPTED", a.restaurants().get(1)).status()).isEqualTo(403); // not the owner
        assertThat(api.status(id, "BOGUS", restaurant).status()).isEqualTo(400);

        TestApi.expect(api.status(id, "ACCEPTED", restaurant), 200);
        assertThat(api.status(id, "ACCEPTED", restaurant).status()).isEqualTo(409);       // no repeats
        assertThat(api.status(id, "CANCELLED", customer).status()).isEqualTo(403);        // too late for customer
        TestApi.expect(api.status(id, "CANCELLED", restaurant), 200);
        assertThat(api.status(id, "READY", restaurant).status()).isEqualTo(409);          // terminal
    }

    @Test
    void customerCanCancelWhilePlacedAndOthersCannotSeeTheOrder() {
        var a = api.actors(1, 1, 2, 2, TestApi.randomPoint());
        String id = api.createOrder(a.customers().get(0), a.restaurants().get(0), UUID.randomUUID().toString(), 100)
                .body().get("id").asString();
        assertThat(api.get("/api/orders/" + id, a.customers().get(1).token()).status()).isEqualTo(403);
        assertThat(api.get("/api/orders/" + id, a.riders().get(0).token()).status()).isEqualTo(403);
        assertThat(api.get("/api/orders/" + UUID.randomUUID(), a.customers().get(0).token()).status()).isEqualTo(404);
        TestApi.expect(api.status(id, "CANCELLED", a.customers().get(0)), 200);
    }

    @Test
    void validationAndAuthErrorsUseTheOneErrorShape() {
        var a = api.actors(0, 1, 1, 2, TestApi.randomPoint());
        Res bad = api.call("POST", "/api/orders", Map.of("total", -5), a.customers().get(0).token(),
                Map.of("Idempotency-Key", "k-" + UUID.randomUUID()));
        Res noAuth = api.get("/api/orders/" + UUID.randomUUID(), null);
        Res badToken = api.get("/api/orders/" + UUID.randomUUID(), "not-a-jwt");
        Res malformed = api.raw("POST", "/api/orders", "{oops", a.customers().get(0).token(),
                Map.of("Idempotency-Key", "k-" + UUID.randomUUID()));

        assertThat(bad.status()).isEqualTo(400);
        assertThat(bad.code()).isEqualTo("VALIDATION_ERROR");
        assertThat(noAuth.status()).isEqualTo(401);
        assertThat(badToken.status()).isEqualTo(401);
        assertThat(malformed.status()).isEqualTo(400);
        for (Res r : new Res[]{bad, noAuth, badToken, malformed}) {
            assertThat(r.body().path("error").has("code")).isTrue();
            assertThat(r.body().path("error").has("message")).isTrue();
            assertThat(r.body().path("error").has("details")).isTrue();
            assertThat(r.body().path("error").path("request_id").asString()).isNotBlank();
        }
    }

    @Test
    void fullLifecycleReleasesRiderCapacity() throws Exception {
        var a = api.actors(1, 1, 1, 1, TestApi.randomPoint());
        var rider = a.riders().get(0);
        String id = api.readyOrder(a.customers().get(0), a.restaurants().get(0), 120);
        String offerId = waitForOffer(rider, id);
        TestApi.expect(api.post("/api/riders/" + rider.id() + "/offers/" + offerId + "/accept", null, rider.token()), 200);
        TestApi.expect(api.status(id, "PICKED_UP", rider), 200);
        TestApi.expect(api.status(id, "DELIVERED", rider), 200);
        assertThat(jdbc.queryForObject("SELECT active_orders FROM riders WHERE id = ?::uuid", Integer.class, rider.id()))
                .isZero();

        // the timeline tells the whole story, in order, and only to people allowed to see the order
        var timeline = TestApi.expect(api.get("/api/orders/" + id + "/timeline", a.customers().get(0).token()), 200).body();
        assertThat(timeline.get("status").asString()).isEqualTo("DELIVERED");
        var statuses = timeline.get("events").valueStream().map(e -> e.path("to_status").asString(""))
                .filter(st -> !st.isEmpty()).toList();
        assertThat(statuses).containsSubsequence("PLACED", "ACCEPTED", "READY", "PICKED_UP", "DELIVERED");
        var stranger = api.actors(0, 0, 1, 1, TestApi.randomPoint()).customers().get(0);
        assertThat(api.get("/api/orders/" + id + "/timeline", stranger.token()).status()).isIn(403, 404);
    }

    private String waitForOffer(TestApi.Actor rider, String orderId) {
        return api.awaitOffer(rider, orderId);
    }
}
