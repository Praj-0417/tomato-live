package com.tomato.live.order;

import static com.tomato.live.auth.Role.ADMIN;
import static com.tomato.live.auth.Role.CUSTOMER;
import static com.tomato.live.auth.Role.RESTAURANT;
import static com.tomato.live.auth.Role.RIDER;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class OrderTransitionsTest {

    @ParameterizedTest
    @CsvSource({
            "PLACED,ACCEPTED", "ACCEPTED,READY", "READY,PICKED_UP", "PICKED_UP,DELIVERED",
            "PLACED,CANCELLED", "ACCEPTED,CANCELLED", "READY,CANCELLED"})
    void happyPathAndCancellationsAreLegal(OrderStatus from, OrderStatus to) {
        assertThat(OrderTransitions.isLegal(from, to)).isTrue();
    }

    @ParameterizedTest
    @CsvSource({
            "PLACED,READY", "PLACED,PICKED_UP", "PLACED,DELIVERED", "ACCEPTED,PICKED_UP", "READY,DELIVERED",
            "ACCEPTED,PLACED", "READY,ACCEPTED", "PICKED_UP,READY", "PICKED_UP,CANCELLED",
            "DELIVERED,CANCELLED", "CANCELLED,PLACED", "DELIVERED,PICKED_UP", "PLACED,PLACED"})
    void everythingElseIsIllegal(OrderStatus from, OrderStatus to) {
        assertThat(OrderTransitions.isLegal(from, to)).isFalse();
    }

    @Test
    void terminalStatesHaveNoExits() {
        assertThat(OrderTransitions.nextStates(OrderStatus.DELIVERED)).isEmpty();
        assertThat(OrderTransitions.nextStates(OrderStatus.CANCELLED)).isEmpty();
    }

    @Test
    void rolesPerMove() {
        assertThat(OrderTransitions.rolesFor(OrderStatus.PLACED, OrderStatus.ACCEPTED)).containsExactlyInAnyOrder(RESTAURANT, ADMIN);
        assertThat(OrderTransitions.rolesFor(OrderStatus.READY, OrderStatus.PICKED_UP)).containsExactlyInAnyOrder(RIDER, ADMIN);
        assertThat(OrderTransitions.rolesFor(OrderStatus.PLACED, OrderStatus.CANCELLED)).contains(CUSTOMER);
        assertThat(OrderTransitions.rolesFor(OrderStatus.ACCEPTED, OrderStatus.CANCELLED)).doesNotContain(CUSTOMER);
    }
}
