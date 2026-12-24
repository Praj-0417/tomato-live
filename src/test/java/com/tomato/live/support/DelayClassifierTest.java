package com.tomato.live.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.order.OrderRow;
import com.tomato.live.order.OrderStatus;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class DelayClassifierTest {

    final DelayClassifier c = new DelayClassifier(new SupportProperties(null, null, null, 0, 0, null, null, null, null, null, null, null, null, null, null, null, 20));
    final OffsetDateTime now = OffsetDateTime.now();

    OrderRow order(OrderStatus s, String payment, UUID rider, int minutesAgo) {
        OffsetDateTime t = now.minusMinutes(minutesAgo);
        return new OrderRow(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), rider, s, payment,
                BigDecimal.TEN, "[]", 0, 0, 0, 0, t, t, s == OrderStatus.READY ? t : null, null, null, null);
    }

    DelayClassifier.Context ctx(List<String> events, Boolean online, int backlog) {
        return new DelayClassifier.Context(events, online, backlog, null, null, now);
    }

    @Test
    void unpaid() {
        var r = c.classify(order(OrderStatus.PLACED, "PENDING", null, 10), ctx(List.of(), null, 0));
        assertThat(r.reason()).isEqualTo(DelayReason.PAYMENT_PENDING);
        assertThat(r.delayed()).isTrue();
    }

    @Test
    void restaurantSlowToAcceptAndToCook() {
        assertThat(c.classify(order(OrderStatus.PLACED, "PAID", null, 10), ctx(List.of(), null, 0)).reason())
                .isEqualTo(DelayReason.RESTAURANT_SLOW);
        assertThat(c.classify(order(OrderStatus.ACCEPTED, "PAID", null, 30), ctx(List.of(), null, 0)).reason())
                .isEqualTo(DelayReason.RESTAURANT_SLOW);
        assertThat(c.classify(order(OrderStatus.ACCEPTED, "PAID", null, 5), ctx(List.of(), null, 0)).delayed()).isFalse();
    }

    @Test
    void noRiderVersusHighDemand() {
        var ready = order(OrderStatus.READY, "PAID", null, 5);
        assertThat(c.classify(ready, ctx(List.of("NO_RIDER_AVAILABLE"), null, 3)).reason()).isEqualTo(DelayReason.NO_RIDER_AVAILABLE);
        assertThat(c.classify(ready, ctx(List.of("NO_RIDER_AVAILABLE"), null, 50)).reason()).isEqualTo(DelayReason.HIGH_DEMAND);
    }

    @Test
    void riderOffline() {
        var r = c.classify(order(OrderStatus.PICKED_UP, "PAID", UUID.randomUUID(), 20), ctx(List.of(), false, 0));
        assertThat(r.reason()).isEqualTo(DelayReason.RIDER_OFFLINE);
        assertThat(c.classify(order(OrderStatus.PICKED_UP, "PAID", UUID.randomUUID(), 20), ctx(List.of(), true, 0)).delayed())
                .isFalse();
    }

    /** QA BUG-06: an online rider who is hours late is still a delay. */
    @Test
    void riderStageTakingFarTooLongIsRiderDelayed() {
        UUID rider = UUID.randomUUID();
        OffsetDateTime threeHoursAgo = now.minusHours(3);
        var pickedUp = new OrderRow(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), rider, OrderStatus.PICKED_UP,
                "PAID", BigDecimal.TEN, "[]", 0, 0, 0, 0, threeHoursAgo, threeHoursAgo, threeHoursAgo, threeHoursAgo,
                threeHoursAgo, null);
        var r = c.classify(pickedUp, ctx(List.of(), true, 0));
        assertThat(r.reason()).isEqualTo(DelayReason.RIDER_DELAYED);
        assertThat(r.delayed()).isTrue();

        var assigned = new OrderRow(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), rider, OrderStatus.READY,
                "PAID", BigDecimal.TEN, "[]", 0, 0, 0, 0, threeHoursAgo, threeHoursAgo, threeHoursAgo, threeHoursAgo,
                null, null);
        assertThat(c.classify(assigned, ctx(List.of(), true, 0)).reason()).isEqualTo(DelayReason.RIDER_DELAYED);

        var fresh = new OrderRow(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), rider, OrderStatus.PICKED_UP,
                "PAID", BigDecimal.TEN, "[]", 0, 0, 0, 0, now, now, now, now, now.minusMinutes(5), null);
        assertThat(c.classify(fresh, ctx(List.of(), true, 0)).delayed()).isFalse();
    }
}
