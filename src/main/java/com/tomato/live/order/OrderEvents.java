package com.tomato.live.order;

import java.util.UUID;

/**
 * Domain events the order module publishes. The order module owns the state machine and
 * nothing else: dispatch (offers, jobs, rider slots) and tracking (Redis projections, SSE)
 * react to these events, so neither is a dependency of {@code order}.
 *
 * <p>Both events are published synchronously inside the status-change transaction, so a
 * listener that writes to Postgres commits or rolls back together with the order.
 */
public final class OrderEvents {

    private OrderEvents() {
    }

    /**
     * About to cancel: published before the order row is updated, so listeners can lock
     * what they own first (dispatch cancels pending offers here). Lock order is always
     * offers → orders → riders, the same as the accept transaction, so the two never deadlock.
     */
    public record Cancelling(UUID orderId) {
    }

    /**
     * The compare-and-set succeeded. {@code riderId} is the rider assigned when it happened
     * (null if none).
     */
    public record StatusChanged(UUID orderId, OrderStatus from, OrderStatus to, UUID riderId) {
    }
}
