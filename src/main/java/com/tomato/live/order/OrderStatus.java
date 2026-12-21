package com.tomato.live.order;

/** Order lifecycle. DELIVERED and CANCELLED are terminal. */
public enum OrderStatus {
    PLACED, ACCEPTED, READY, PICKED_UP, DELIVERED, CANCELLED;

    public boolean isTerminal() {
        return this == DELIVERED || this == CANCELLED;
    }

    /** Column stamped when an order enters this status, or null. Fixed strings, never user input. */
    String timestampColumn() {
        return switch (this) {
            case READY -> "ready_at";
            case PICKED_UP -> "picked_up_at";
            case DELIVERED -> "delivered_at";
            case CANCELLED -> "cancelled_at";
            default -> null;
        };
    }
}
