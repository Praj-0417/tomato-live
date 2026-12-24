package com.tomato.live.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Deterministic path (no Azure config in tests): grounded answers, ownership, classifier, rate limit. */
class SupportIT extends IntegrationTest {

    @Test
    void whereIsMyOrderIsAnsweredFromToolResults() {
        var a = api.actors(0, 1, 1, 2, TestApi.randomPoint());
        var c = a.customers().get(0);
        String id = api.createOrder(c, a.restaurants().get(0), UUID.randomUUID().toString(), 50).body().get("id").asString();

        var r = TestApi.expect(api.post("/api/support/ask", Map.of("order_id", id, "question", "Where is my order?"),
                c.token()), 200).body();

        assertThat(r.get("intent").asString()).isEqualTo("WHERE_IS_MY_ORDER");
        assertThat(r.get("order_status").asString()).isEqualTo("PLACED");
        assertThat(r.get("answer").asString()).contains("payment has not been confirmed");
        assertThat(r.get("tools_used").valueStream().map(t -> t.get("name").asString()))
                .containsExactly("get_order", "get_order_timeline", "get_rider_location", "get_eta");
        assertThat(r.get("tools_used").get(0).get("result").get("status").asString()).isEqualTo("PLACED");
    }

    @Test
    void whyIsItLateExplainsTheClassifiedReason() {
        double[] p = TestApi.randomPoint();
        var a = api.actors(0, 1, 1, 2, p); // no riders anywhere near
        var c = a.customers().get(0);
        String id = api.readyOrder(c, a.restaurants().get(0), 75);
        // dispatch records NO_RIDER_AVAILABLE within a poll or two
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).until(() -> jdbc.queryForObject(
                "SELECT count(*)::int FROM order_events WHERE order_id = ?::uuid AND type = 'NO_RIDER_AVAILABLE'",
                Integer.class, id) > 0);
        var r = TestApi.expect(api.post("/api/support/ask", Map.of("order_id", id, "question", "Why is my food so late?"),
                c.token()), 200).body();

        assertThat(r.get("intent").asString()).isEqualTo("WHY_LATE");
        assertThat(r.get("delay").get("reason").asString()).isIn("NO_RIDER_AVAILABLE", "HIGH_DEMAND");
        assertThat(r.get("answer").asString()).contains("ready").contains("rider");
    }

    @Test
    void cannotAskAboutSomeoneElsesOrder() {
        var a = api.actors(0, 1, 2, 2, TestApi.randomPoint());
        String id = api.createOrder(a.customers().get(0), a.restaurants().get(0), UUID.randomUUID().toString(), 50)
                .body().get("id").asString();
        var r = api.post("/api/support/ask", Map.of("order_id", id, "question", "where is it"), a.customers().get(1).token());
        assertThat(r.status()).isEqualTo(403);
    }

    @Test
    void askIsRateLimitedPerUser() {
        var a = api.actors(0, 1, 1, 2, TestApi.randomPoint());
        var c = a.customers().get(0);
        api.createOrder(c, a.restaurants().get(0), UUID.randomUUID().toString(), 50);
        int limited = 0;
        for (int i = 0; i < 12; i++) {
            var r = api.post("/api/support/ask", Map.of("question", "where is my order"), c.token());
            if (r.status() == 429) {
                limited++;
                assertThat(r.code()).isEqualTo("RATE_LIMITED");
            }
        }
        assertThat(limited).isEqualTo(2);
    }

    @Test
    void opsDelayViewIsAdminOnly() {
        var a = api.actors(0, 1, 1, 2, TestApi.randomPoint());
        String admin = TestApi.expect(api.post("/api/auth/login",
                Map.of("email", "admin@test.local", "password", "admin-pass-123"), null), 200).body().get("token").asString();
        api.createOrder(a.customers().get(0), a.restaurants().get(0), UUID.randomUUID().toString(), 50);

        assertThat(api.get("/api/support/delays", a.customers().get(0).token()).status()).isEqualTo(403);
        var r = TestApi.expect(api.get("/api/support/delays?all=true", admin), 200).body();
        assertThat(r.get("orders").isArray()).isTrue();
        assertThat(r.get("orders").valueStream().map(o -> o.get("reason").asString()))
                .allMatch(s -> s.matches("NO_RIDER_AVAILABLE|RESTAURANT_SLOW|RIDER_OFFLINE|RIDER_DELAYED|PAYMENT_PENDING|HIGH_DEMAND|NONE"));
    }

    /** QA BUG-10: an order id written in the question picks that order, and the camelCase field works. */
    @Test
    void orderIdInTheQuestionOrCamelCaseFieldIsUsed() {
        var a = api.actors(0, 1, 1, 2, TestApi.randomPoint());
        var c = a.customers().get(0);
        String older = api.createOrder(c, a.restaurants().get(0), java.util.UUID.randomUUID().toString(), 40)
                .body().get("id").asString();
        api.createOrder(c, a.restaurants().get(0), java.util.UUID.randomUUID().toString(), 60);

        var byText = TestApi.expect(api.post("/api/support/ask",
                Map.of("question", "Where is order " + older + "?"), c.token()), 200).body();
        assertThat(byText.get("order_id").asString()).isEqualTo(older);

        var byCamel = TestApi.expect(api.post("/api/support/ask",
                Map.of("orderId", older, "question", "where is it"), c.token()), 200).body();
        assertThat(byCamel.get("order_id").asString()).isEqualTo(older);
    }
}
