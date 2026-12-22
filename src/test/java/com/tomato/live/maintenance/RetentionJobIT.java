package com.tomato.live.maintenance;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.support.IntegrationTest;
import com.tomato.live.support.TestApi;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class RetentionJobIT extends IntegrationTest {

    @Autowired RetentionJob retention;

    @Test
    void deletesOnlyOldRowsNothingReads() {
        var a = api.actors(0, 1, 1, 2, TestApi.randomPoint());
        String oldKey = UUID.randomUUID().toString();
        String newKey = UUID.randomUUID().toString();
        String oldOrder = api.createOrder(a.customers().get(0), a.restaurants().get(0), oldKey, 50).body().get("id").asString();
        api.createOrder(a.customers().get(0), a.restaurants().get(0), newKey, 60);
        jdbc.update("UPDATE idempotency_keys SET created_at = now() - interval '8 days' WHERE idem_key = ?", oldKey);

        retention.run();

        assertThat(count("SELECT count(*) FROM idempotency_keys WHERE idem_key = ?", oldKey)).isZero();
        assertThat(count("SELECT count(*) FROM idempotency_keys WHERE idem_key = ?", newKey)).isEqualTo(1);
        // the order itself and its timeline are never touched
        assertThat(count("SELECT count(*) FROM orders WHERE id = ?::uuid", oldOrder)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM order_events WHERE order_id = ?::uuid", oldOrder)).isPositive();
    }

    private int count(String sql, Object arg) {
        return jdbc.queryForObject(sql, Integer.class, arg);
    }
}
