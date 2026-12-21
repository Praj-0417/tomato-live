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
        var req = new CreateOrderRequest(r, List.of(new Item("a", new BigDecimal("10"), 1)), new BigDecimal("99.5"), null);
        assertThat(OrderService.resolveTotal(req)).isEqualByComparingTo("99.50");
    }

    @Test
    void otherwiseSumOfItems() {
        var req = new CreateOrderRequest(r, List.of(new Item("a", new BigDecimal("10.25"), 2),
                new Item("b", new BigDecimal("5"), null)), null, null);
        assertThat(OrderService.resolveTotal(req)).isEqualByComparingTo("25.50");
    }

    @Test
    void noPriceNoTotalIsRejected() {
        var req = new CreateOrderRequest(r, List.of(new Item("a", null, 1)), null, null);
        assertThatThrownBy(() -> OrderService.resolveTotal(req)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> OrderService.resolveTotal(new CreateOrderRequest(r, null, null, null)))
                .isInstanceOf(ApiException.class);
    }
}
