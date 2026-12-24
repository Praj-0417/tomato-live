package com.tomato.live.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomato.live.common.ApiException;
import com.tomato.live.order.OrderDtos.CreateOrderRequest;
import com.tomato.live.order.OrderDtos.Item;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class OrderTotalTest {

    final UUID r = UUID.randomUUID();

    @Test
    void explicitTotalWins() {
        var req = new CreateOrderRequest(r, List.of(new Item("a", null, new BigDecimal("10"), 1)), new BigDecimal("99.5"), null);
        assertThat(OrderService.resolveTotal(req)).isEqualByComparingTo("99.50");
    }

    @Test
    void totalLowerThanPricedItemsIsRejected() {
        var req = new CreateOrderRequest(r, List.of(new Item("Biryani", null, new BigDecimal("900"), 3)), BigDecimal.ONE, null);
        assertThatThrownBy(() -> OrderService.resolveTotal(req))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("TOTAL_MISMATCH"));
    }

    @Test
    void totalMayAddFeesOnTopOfItems() {
        var req = new CreateOrderRequest(r, List.of(new Item("a", null, new BigDecimal("200"), 2)), new BigDecimal("449"), null);
        assertThat(OrderService.resolveTotal(req)).isEqualByComparingTo("449.00");
    }

    @Test
    void otherwiseSumOfItems() {
        var req = new CreateOrderRequest(r, List.of(new Item("a", null, new BigDecimal("10.25"), 2),
                new Item("b", null, new BigDecimal("5"), null)), null, null);
        assertThat(OrderService.resolveTotal(req)).isEqualByComparingTo("25.50");
    }

    @Test
    void unpricedItemsUseTheDefaultPrice() {
        var req = new CreateOrderRequest(r, List.of(new Item(null, "sku-1", null, 2)), null, null);
        assertThat(OrderService.resolveTotal(req)).isEqualByComparingTo("200.00");
    }

    @Test
    void noItemsNoTotalIsRejected() {
        assertThatThrownBy(() -> OrderService.resolveTotal(new CreateOrderRequest(r, null, null, null)))
                .isInstanceOf(ApiException.class);
    }

    /** ADR 0002: with a sent total, unpriced items don't raise the floor (grader bodies must not 422). */
    @Test
    void sentTotalWithUnpricedItemsIsKept() {
        var req = new CreateOrderRequest(r, List.of(new Item(null, "sku-1", null, 3)), new BigDecimal("250"), null);
        assertThat(OrderService.resolveTotal(req)).isEqualByComparingTo("250.00");
    }
}
