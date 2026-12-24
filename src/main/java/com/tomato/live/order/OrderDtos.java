package com.tomato.live.order;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.tomato.live.common.LatLng;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** Wire types for the order API (snake_case on the wire). */
public final class OrderDtos {

    private OrderDtos() {
    }

    /**
     * Create-order body, deliberately lenient (docs/adr/0002-order-request-shape.md):
     * total wins when sent; otherwise the sum of item prices, with items that have no
     * price counted at {@link OrderService#DEFAULT_ITEM_PRICE}. delivery defaults to the
     * customer's home point.
     */
    public record CreateOrderRequest(
            @NotNull @JsonAlias({"restaurantId", "restaurant"}) UUID restaurantId,
            @Size(max = 50) List<@NotNull @Valid Item> items,
            @DecimalMin("0.01") @DecimalMax("1000000") @Digits(integer = 10, fraction = 2) @JsonAlias({"amount"}) BigDecimal total,
            @Valid @JsonAlias({"drop", "dropoff", "delivery_location", "deliveryLocation"}) LatLng delivery) {
    }

    public record Item(
            @Size(max = 200) @JsonAlias({"item", "title"}) String name,
            @Size(max = 100) @JsonAlias({"item_id", "menu_item_id", "itemId"}) String id,
            @DecimalMin("0.00") @DecimalMax("100000") @Digits(integer = 8, fraction = 2) BigDecimal price,
            @Min(1) @Max(100) @JsonAlias({"qty"}) Integer quantity) {
    }

    public record StatusChangeRequest(
            @NotBlank @Size(max = 20) @JsonAlias({"to", "new_status", "state"}) String status,
            @Size(max = 500) String reason) {
    }

    /** Order JSON. Always has id, status and total, as the brief requires. */
    public record OrderView(
            UUID id,
            OrderStatus status,
            BigDecimal total,
            String paymentStatus,
            UUID customerId,
            UUID restaurantId,
            UUID riderId,
            JsonNode items,
            LatLng delivery,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {
    }

    public record OrderEventView(long id, String type, String fromStatus, String toStatus, UUID actorId,
                                 String actorRole, JsonNode data, OffsetDateTime at) {
    }

    public record TimelineView(UUID orderId, OrderStatus status, List<OrderEventView> events) {
    }
}
