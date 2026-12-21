package com.tomato.live.order;

import com.tomato.live.auth.CurrentUser;
import com.tomato.live.common.IdempotencyService;
import com.tomato.live.order.OrderDtos.CreateOrderRequest;
import com.tomato.live.order.OrderDtos.OrderView;
import com.tomato.live.order.OrderDtos.StatusChangeRequest;
import com.tomato.live.order.OrderDtos.TimelineView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/orders")
@Tag(name = "Orders", description = "Create orders (idempotent) and move them through the state machine")
@SecurityRequirement(name = "bearer")
public class OrderController {

    private final OrderService service;

    public OrderController(OrderService service) {
        this.service = service;
    }

    @PostMapping
    @Operation(summary = "Place an order (customer). Same Idempotency-Key + same body returns the original order; "
            + "same key + different body returns 422.")
    public ResponseEntity<JsonNode> create(
            @Parameter(description = "Unique key per logical order, e.g. a UUID", required = true)
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody CreateOrderRequest req) {
        IdempotencyService.Result r = service.create(CurrentUser.get(), idempotencyKey, req);
        return ResponseEntity.status(r.status())
                .header("Idempotent-Replayed", Boolean.toString(r.replayed()))
                .body(r.body());
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get an order (owner customer, owner restaurant, assigned rider, admin)")
    public OrderView get(@PathVariable UUID id) {
        return service.get(CurrentUser.get(), id);
    }

    @GetMapping
    @Operation(summary = "List my orders (by role); admins see all")
    public Map<String, List<OrderView>> list(@RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit) {
        return Map.of("orders", service.list(CurrentUser.get(), limit));
    }

    @PostMapping("/{id}/status")
    @Operation(summary = "Change status. Legal moves: PLACED→ACCEPTED (restaurant, after payment), ACCEPTED→READY "
            + "(restaurant), READY→PICKED_UP (assigned rider), PICKED_UP→DELIVERED (assigned rider), and CANCELLED per "
            + "ADR 0003. Illegal moves return 409.")
    public OrderView changeStatus(@PathVariable UUID id, @Valid @RequestBody StatusChangeRequest req) {
        return service.changeStatus(CurrentUser.get(), id, req.status(), req.reason());
    }

    @GetMapping("/{id}/timeline")
    @Operation(summary = "Order event timeline")
    public TimelineView timeline(@PathVariable UUID id) {
        return service.timeline(CurrentUser.get(), id);
    }
}
