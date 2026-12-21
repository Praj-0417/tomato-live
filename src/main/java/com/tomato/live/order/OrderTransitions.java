package com.tomato.live.order;

import static com.tomato.live.auth.Role.ADMIN;
import static com.tomato.live.auth.Role.CUSTOMER;
import static com.tomato.live.auth.Role.RESTAURANT;
import static com.tomato.live.auth.Role.RIDER;
import static com.tomato.live.order.OrderStatus.ACCEPTED;
import static com.tomato.live.order.OrderStatus.CANCELLED;
import static com.tomato.live.order.OrderStatus.DELIVERED;
import static com.tomato.live.order.OrderStatus.PICKED_UP;
import static com.tomato.live.order.OrderStatus.PLACED;
import static com.tomato.live.order.OrderStatus.READY;

import com.tomato.live.auth.Role;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The order state machine as data: (from, to) → roles allowed to make that move.
 * Anything not in this table is illegal and answered with 409. The database repeats
 * the "from" check with UPDATE ... WHERE status = :from, so two racing transitions
 * cannot both win. Cancellation rules are in docs/adr/0003-order-state-machine.md.
 */
public final class OrderTransitions {

    private static final Map<OrderStatus, Map<OrderStatus, Set<Role>>> TABLE = new EnumMap<>(OrderStatus.class);

    static {
        allow(PLACED, ACCEPTED, RESTAURANT, ADMIN);
        allow(PLACED, CANCELLED, CUSTOMER, RESTAURANT, ADMIN);
        allow(ACCEPTED, READY, RESTAURANT, ADMIN);
        allow(ACCEPTED, CANCELLED, RESTAURANT, ADMIN);
        allow(READY, PICKED_UP, RIDER, ADMIN);
        allow(READY, CANCELLED, RESTAURANT, ADMIN);
        allow(PICKED_UP, DELIVERED, RIDER, ADMIN);
    }

    private OrderTransitions() {
    }

    private static void allow(OrderStatus from, OrderStatus to, Role... roles) {
        TABLE.computeIfAbsent(from, k -> new EnumMap<>(OrderStatus.class)).put(to, EnumSet.copyOf(List.of(roles)));
    }

    /** Roles allowed to move from → to, or an empty set when the move is illegal for everyone. */
    public static Set<Role> rolesFor(OrderStatus from, OrderStatus to) {
        return TABLE.getOrDefault(from, Map.of()).getOrDefault(to, Set.of());
    }

    public static boolean isLegal(OrderStatus from, OrderStatus to) {
        return !rolesFor(from, to).isEmpty();
    }

    public static Set<OrderStatus> nextStates(OrderStatus from) {
        return TABLE.getOrDefault(from, Map.of()).keySet();
    }
}
