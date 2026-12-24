package com.tomato.live.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.support.IntegrationTest;
import com.tomato.live.support.TestApi;
import com.tomato.live.support.TestApi.Res;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class WebhookIT extends IntegrationTest {

    private String newOrder(double total) {
        var a = api.actors(0, 1, 1, 2, TestApi.randomPoint());
        return api.createOrder(a.customers().get(0), a.restaurants().get(0), UUID.randomUUID().toString(), total)
                .body().get("id").asString();
    }

    private String body(String eventId, String orderId, Object amount) {
        return TestApi.JSON.writeValueAsString(Map.of("id", eventId, "type", "payment.succeeded",
                "data", Map.of("order_id", orderId, "amount", amount)));
    }

    private Res send(String body, String signature) {
        return api.raw("POST", "/api/payments/webhook", body, null,
                signature == null ? Map.of() : Map.of("X-Signature", signature));
    }

    private String paymentStatus(String orderId) {
        return jdbc.queryForObject("SELECT payment_status FROM orders WHERE id = ?::uuid", String.class, orderId);
    }

    @Test
    void forgedSignaturesAreRejected() {
        String order = newOrder(100);
        String b = body("evt_" + UUID.randomUUID(), order, 100);
        long t = TestApi.now();
        assertThat(send(b, null).status()).isEqualTo(401);
        assertThat(send(b, TestApi.sign(b, t, "whsec_wrong")).code()).isEqualTo("INVALID_SIGNATURE");
        assertThat(send(b, "t=" + t + ",v1=deadbeef").status()).isEqualTo(401);
        // signature over a different body (tampered amount)
        assertThat(send(body("evt_x", order, 1), TestApi.sign(b, t)).status()).isEqualTo(401);
        assertThat(paymentStatus(order)).isEqualTo("PENDING");
    }

    @Test
    void staleTimestampIsRejected() {
        String order = newOrder(100);
        String b = body("evt_" + UUID.randomUUID(), order, 100);
        Res r = send(b, TestApi.sign(b, TestApi.now() - 301));
        assertThat(r.status()).isEqualTo(401);
        assertThat(r.code()).isEqualTo("STALE_SIGNATURE");
        assertThat(paymentStatus(order)).isEqualTo("PENDING");
    }

    @Test
    void replayIsANoOp() {
        String order = newOrder(100);
        String evt = "evt_" + UUID.randomUUID();
        String b = body(evt, order, 100);
        String sig = TestApi.sign(b, TestApi.now());

        Res first = send(b, sig);
        Res replay = send(b, sig);

        assertThat(first.status()).isEqualTo(200);
        assertThat(first.body().get("duplicate").asBoolean()).isFalse();
        assertThat(replay.status()).isEqualTo(409);
        assertThat(replay.code()).isEqualTo("DUPLICATE_EVENT");
        assertThat(jdbc.queryForObject("SELECT count(*)::int FROM payment_events WHERE event_id = ?", Integer.class, evt))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*)::int FROM order_events WHERE order_id = ?::uuid AND type = 'PAYMENT_SUCCEEDED'",
                Integer.class, order)).isEqualTo(1);
        assertThat(paymentStatus(order)).isEqualTo("PAID");
    }

    @Test
    void amountMustEqualOrderTotal() {
        String order = newOrder(250.50);
        String evt = "evt_" + UUID.randomUUID();
        String wrong = body(evt, order, 250);
        Res r = send(wrong, TestApi.sign(wrong, TestApi.now()));
        assertThat(r.status()).isEqualTo(422);
        assertThat(r.code()).isEqualTo("AMOUNT_MISMATCH");
        assertThat(paymentStatus(order)).isEqualTo("PENDING");

        // the failed event was not recorded, so the corrected event with the same id still works
        String right = body(evt, order, 250.5);
        assertThat(send(right, TestApi.sign(right, TestApi.now())).status()).isEqualTo(200);
        assertThat(paymentStatus(order)).isEqualTo("PAID");
    }

    @Test
    void parallelDuplicateDeliveriesProcessOnce() throws Exception {
        String order = newOrder(100);
        String b = body("evt_" + UUID.randomUUID(), order, 100);
        String sig = TestApi.sign(b, TestApi.now());
        var pool = java.util.concurrent.Executors.newFixedThreadPool(10);
        var go = new java.util.concurrent.CountDownLatch(1);
        var futures = new java.util.ArrayList<java.util.concurrent.Future<Res>>();
        for (int i = 0; i < 10; i++) {
            futures.add(pool.submit(() -> {
                go.await();
                return send(b, sig);
            }));
        }
        go.countDown();
        int ok = 0;
        int dup = 0;
        for (var f : futures) {
            int s = f.get().status();
            ok += s == 200 ? 1 : 0;
            dup += s == 409 ? 1 : 0;
        }
        pool.shutdown();
        assertThat(ok).isEqualTo(1);
        assertThat(dup).isEqualTo(9);
        assertThat(jdbc.queryForObject("SELECT count(*)::int FROM order_events WHERE order_id = ?::uuid AND type = 'PAYMENT_SUCCEEDED'",
                Integer.class, order)).isEqualTo(1);
    }

    /** QA BUG-12: a second, different payment for a paid order leaves a trace for ops. */
    @Test
    void secondPaymentOnAPaidOrderIsRecordedOnTheTimeline() {
        String order = newOrder(100);
        String first = body("evt_" + UUID.randomUUID(), order, 100);
        assertThat(send(first, TestApi.sign(first, TestApi.now())).status()).isEqualTo(200);
        String second = body("evt_" + UUID.randomUUID(), order, 100);
        var r = send(second, TestApi.sign(second, TestApi.now()));

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body().get("result").asString()).isEqualTo("already_paid");
        assertThat(jdbc.queryForObject("SELECT count(*)::int FROM order_events WHERE order_id = ?::uuid "
                + "AND type = 'SECOND_PAYMENT_ON_PAID_ORDER'", Integer.class, order)).isEqualTo(1);
    }

    @Test
    void unknownOrderIs404() {
        String b = body("evt_" + UUID.randomUUID(), UUID.randomUUID().toString(), 10);
        assertThat(send(b, TestApi.sign(b, TestApi.now())).status()).isEqualTo(404);
    }
}
