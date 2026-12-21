package com.tomato.live.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.support.IntegrationTest;
import com.tomato.live.support.TestApi;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Money on a cancelled order is never silently kept (review M3). */
class RefundIT extends IntegrationTest {

    @Test
    void paymentArrivingAfterCancelIsFlaggedForRefund() {
        var a = api.actors(0, 1, 1, 2, TestApi.randomPoint());
        String id = api.createOrder(a.customers().get(0), a.restaurants().get(0), UUID.randomUUID().toString(), 300)
                .body().get("id").asString();
        TestApi.expect(api.status(id, "CANCELLED", a.customers().get(0)), 200);

        var r = TestApi.expect(api.pay(id, 300, "evt_" + UUID.randomUUID()), 200);

        assertThat(r.body().get("result").asString()).isEqualTo("refund_required");
        assertThat(paymentStatus(id)).isEqualTo("REFUND_REQUIRED");
        assertThat(eventTypes(id)).contains("PAYMENT_ON_CANCELLED_ORDER");
    }

    @Test
    void cancellingAPaidOrderFlagsItForRefund() {
        var a = api.actors(0, 1, 1, 2, TestApi.randomPoint());
        String id = api.createOrder(a.customers().get(0), a.restaurants().get(0), UUID.randomUUID().toString(), 300)
                .body().get("id").asString();
        TestApi.expect(api.pay(id, 300, "evt_" + UUID.randomUUID()), 200);
        TestApi.expect(api.status(id, "CANCELLED", a.customers().get(0)), 200);

        assertThat(paymentStatus(id)).isEqualTo("REFUND_REQUIRED");
        assertThat(eventTypes(id)).contains("REFUND_REQUIRED");
    }

    private String paymentStatus(String id) {
        return jdbc.queryForObject("SELECT payment_status FROM orders WHERE id = ?::uuid", String.class, id);
    }

    private java.util.List<String> eventTypes(String id) {
        return jdbc.queryForList("SELECT type FROM order_events WHERE order_id = ?::uuid", String.class, id);
    }
}
