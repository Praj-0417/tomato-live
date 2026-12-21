package com.tomato.live.order;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

/** An orders row plus the restaurant's location (joined, used by dispatch and ETA). */
public record OrderRow(
        UUID id,
        UUID customerId,
        UUID restaurantId,
        UUID riderId,
        OrderStatus status,
        String paymentStatus,
        BigDecimal total,
        String itemsJson,
        double dropLat,
        double dropLng,
        double restaurantLat,
        double restaurantLng,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt,
        OffsetDateTime readyAt,
        OffsetDateTime assignedAt,
        OffsetDateTime pickedUpAt,
        OffsetDateTime deliveredAt) {

    public boolean isPaid() {
        return "PAID".equals(paymentStatus);
    }
}
