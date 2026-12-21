package com.tomato.live.order;

import com.tomato.live.auth.CurrentUser;
import com.tomato.live.auth.Role;
import com.tomato.live.auth.UserRepository;
import com.tomato.live.common.AfterCommit;
import com.tomato.live.common.ApiException;
import com.tomato.live.common.IdempotencyService;
import com.tomato.live.common.Json;
import com.tomato.live.common.LatLng;
import com.tomato.live.dispatch.DispatchJobRepository;
import com.tomato.live.dispatch.OfferRepository;
import com.tomato.live.dispatch.RiderRepository;
import com.tomato.live.order.OrderDtos.CreateOrderRequest;
import com.tomato.live.order.OrderDtos.Item;
import com.tomato.live.order.OrderDtos.OrderEventView;
import com.tomato.live.order.OrderDtos.OrderView;
import com.tomato.live.order.OrderDtos.TimelineView;
import com.tomato.live.tracking.TrackingState;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Order creation (idempotent) and the state machine.
 *
 * <p>Transactions are opened explicitly with TransactionTemplate rather than
 * {@code @Transactional}, so there is no self-invocation trap and the boundary is
 * visible in the code. Every status change is a compare-and-set in SQL; the in-memory
 * checks only exist to give precise error codes.
 */
@Service
public class OrderService {

    /** Price used for an item sent without one (there is no menu service in scope). */
    public static final BigDecimal DEFAULT_ITEM_PRICE = new BigDecimal("100.00");

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(OrderService.class);

    private final OrderRepository orders;
    private final UserRepository users;
    private final IdempotencyService idempotency;
    private final DispatchJobRepository jobs;
    private final OfferRepository offers;
    private final RiderRepository riders;
    private final TrackingState tracking;
    private final TransactionTemplate tx;
    private final Json json;

    public OrderService(OrderRepository orders, UserRepository users, IdempotencyService idempotency,
                        DispatchJobRepository jobs, OfferRepository offers, RiderRepository riders,
                        TrackingState tracking, TransactionTemplate tx, Json json) {
        this.orders = orders;
        this.users = users;
        this.idempotency = idempotency;
        this.jobs = jobs;
        this.offers = offers;
        this.riders = riders;
        this.tracking = tracking;
        this.tx = tx;
        this.json = json;
    }

    // ---------------------------------------------------------------- create

    public IdempotencyService.Result create(CurrentUser me, String idempotencyKey, CreateOrderRequest req) {
        if (!me.is(Role.CUSTOMER)) {
            throw ApiException.forbidden("Only customers can place orders");
        }
        BigDecimal total = resolveTotal(req);
        return idempotency.execute(me.id(), idempotencyKey, req, 201, () -> insertOrder(me, req, total));
    }

    private OrderView insertOrder(CurrentUser me, CreateOrderRequest req, BigDecimal total) {
        double[] restaurant = orders.restaurantLocation(req.restaurantId())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RESTAURANT_NOT_FOUND", "Restaurant not found"));
        LatLng drop = req.delivery();
        if (drop == null) {
            var user = users.findById(me.id()).orElseThrow();
            drop = user.homeLat() != null
                    ? new LatLng(user.homeLat(), user.homeLng())
                    // no address known: ~1.1 km north of the restaurant (documented in ADR 0002)
                    : new LatLng(restaurant[0] + 0.01, restaurant[1]);
        }
        UUID id = UUID.randomUUID();
        orders.insert(id, me.id(), req.restaurantId(), total, json.write(req.items() == null ? List.of() : req.items()),
                drop.lat(), drop.lng());
        orders.addEvent(id, "ORDER_PLACED", null, OrderStatus.PLACED, me.id(), me.role().name(),
                json.write(Map.of("total", total)));
        log.info("Order {} placed by customer {} total {}", id, me.id(), total);
        return view(orders.find(id).orElseThrow());
    }

    /**
     * The server decides what the customer pays (ADR 0002). Items that carry a price set a
     * floor: a client {@code total} may be higher (delivery fee, taxes, tip) but never lower,
     * otherwise a customer could send {@code total: 1} for a ₹2,700 basket and the payment
     * webhook would happily check the amount against that number. Lower → 422 TOTAL_MISMATCH.
     * With no total, the total is the item sum (unpriced items count {@link #DEFAULT_ITEM_PRICE}).
     */
    static BigDecimal resolveTotal(CreateOrderRequest req) {
        List<Item> items = req.items() == null ? List.of() : req.items();
        if (req.total() == null && items.isEmpty()) {
            throw ApiException.badRequest("VALIDATION_ERROR", "Send total, or at least one item");
        }
        BigDecimal pricedFloor = sum(items.stream().filter(i -> i.price() != null).toList(), BigDecimal.ZERO);
        BigDecimal total;
        if (req.total() != null) {
            total = req.total().setScale(2, RoundingMode.HALF_UP);
            if (total.compareTo(pricedFloor) < 0) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "TOTAL_MISMATCH",
                        "total is lower than the sum of the item prices",
                        Map.<String, Object>of("total", total, "items_total", pricedFloor));
            }
        } else {
            total = sum(items, DEFAULT_ITEM_PRICE);
        }
        if (total.signum() <= 0) {
            throw ApiException.badRequest("VALIDATION_ERROR", "Order total must be greater than zero");
        }
        return total;
    }

    private static BigDecimal sum(List<Item> items, BigDecimal unpricedPrice) {
        return items.stream()
                .map(i -> (i.price() == null ? unpricedPrice : i.price())
                        .multiply(BigDecimal.valueOf(i.quantity() == null ? 1 : i.quantity())))
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(2, RoundingMode.HALF_UP);
    }

    // ---------------------------------------------------------------- read

    public OrderView get(CurrentUser me, UUID id) {
        OrderRow o = orders.find(id).orElseThrow(() -> ApiException.notFound("Order"));
        assertCanView(me, o);
        return view(o);
    }

    public List<OrderView> list(CurrentUser me, int limit) {
        List<OrderRow> rows = switch (me.role()) {
            case CUSTOMER -> orders.findForUser("customer_id", me.id(), limit);
            case RESTAURANT -> orders.findForUser("restaurant_id", me.id(), limit);
            case RIDER -> orders.findForUser("rider_id", me.id(), limit);
            case ADMIN -> orders.findAll(limit);
        };
        return rows.stream().map(this::view).toList();
    }

    public TimelineView timeline(CurrentUser me, UUID id) {
        OrderRow o = orders.find(id).orElseThrow(() -> ApiException.notFound("Order"));
        assertCanView(me, o);
        List<OrderEventView> events = orders.events(id).stream().map(e -> new OrderEventView(e.id(), e.type(),
                e.fromStatus(), e.toStatus(), e.actorId(), e.actorRole(), json.read(e.dataJson()), e.createdAt())).toList();
        return new TimelineView(id, o.status(), events);
    }

    /** Owner customer, owner restaurant, assigned rider, a rider holding an offer, or admin. */
    public void assertCanView(CurrentUser me, OrderRow o) {
        boolean ok = switch (me.role()) {
            case ADMIN -> true;
            case CUSTOMER -> o.customerId().equals(me.id());
            case RESTAURANT -> o.restaurantId().equals(me.id());
            case RIDER -> me.id().equals(o.riderId()) || offers.riderHasPendingOfferFor(me.id(), o.id());
        };
        if (!ok) {
            throw ApiException.forbidden("You do not have access to this order");
        }
    }

    // ---------------------------------------------------------------- state machine

    public OrderView changeStatus(CurrentUser me, UUID id, String rawTarget, String reason) {
        OrderStatus target = parseStatus(rawTarget);
        return tx.execute(s -> {
            OrderRow o = orders.find(id).orElseThrow(() -> ApiException.notFound("Order"));
            OrderStatus from = o.status();

            Set<Role> allowed = OrderTransitions.rolesFor(from, target);
            if (allowed.isEmpty()) {
                throw new ApiException(HttpStatus.CONFLICT, "ILLEGAL_TRANSITION",
                        "Cannot move an order from " + from + " to " + target,
                        Map.of("from", from, "to", target, "allowed_next", OrderTransitions.nextStates(from)));
            }
            if (!allowed.contains(me.role())) {
                throw ApiException.forbidden("Role " + me.role() + " cannot move an order from " + from + " to " + target);
            }
            assertOwnsForTransition(me, o);

            boolean requirePaid = target == OrderStatus.ACCEPTED;
            if (requirePaid && !o.isPaid()) {
                throw ApiException.conflict("PAYMENT_PENDING", "The order cannot be accepted before payment succeeds");
            }
            boolean riderMove = target == OrderStatus.PICKED_UP || target == OrderStatus.DELIVERED;
            if (target == OrderStatus.PICKED_UP && o.riderId() == null) {
                throw ApiException.conflict("RIDER_NOT_ASSIGNED", "No rider has accepted this order yet");
            }

            // Lock order: offers before orders, same as the accept transaction, so the two never deadlock.
            if (target == OrderStatus.CANCELLED) {
                offers.cancelPendingForOrder(id);
            }

            Optional<Optional<UUID>> result = orders.transition(id, from, target, requirePaid,
                    riderMove && me.is(Role.RIDER) ? me.id() : null, target == OrderStatus.PICKED_UP);
            if (result.isEmpty()) {
                throw ApiException.conflict("CONCURRENT_UPDATE",
                        "The order changed while processing this request; fetch it and retry");
            }
            UUID riderId = result.get().orElse(null);

            switch (target) {
                case READY -> jobs.enqueue(id);
                case DELIVERED -> releaseSlot(riderId, id);
                case CANCELLED -> {
                    // a worker may have committed an offer between our first sweep and the CAS above
                    offers.cancelPendingForOrder(id);
                    jobs.closeForOrder(id, "CANCELLED");
                    if (riderId != null) {
                        releaseSlot(riderId, id);
                    }
                    if (orders.flagRefundIfPaid(id)) {
                        orders.addEvent(id, "REFUND_REQUIRED", null, null, me.id(), me.role().name(), "{}");
                        log.warn("Order {} cancelled after payment; flagged REFUND_REQUIRED", id);
                    }
                }
                default -> {
                }
            }
            Map<String, Object> data = new LinkedHashMap<>();
            if (reason != null && !reason.isBlank()) {
                data.put("reason", reason);
            }
            orders.addEvent(id, "STATUS_CHANGED", from, target, me.id(), me.role().name(), json.write(data));
            log.info("Order {} {} -> {} by {} {}", id, from, target, me.role(), me.id());
            AfterCommit.run(() -> tracking.statusChanged(id, target, riderId));
            return view(orders.find(id).orElseThrow());
        });
    }

    private void releaseSlot(UUID riderId, UUID orderId) {
        if (!riders.releaseSlot(riderId)) {
            log.error("Capacity counter drift: rider {} had active_orders = 0 when order {} ended", riderId, orderId);
        }
    }

    private void assertOwnsForTransition(CurrentUser me, OrderRow o) {
        boolean owns = switch (me.role()) {
            case ADMIN -> true;
            case CUSTOMER -> o.customerId().equals(me.id());
            case RESTAURANT -> o.restaurantId().equals(me.id());
            case RIDER -> me.id().equals(o.riderId());
        };
        if (!owns) {
            throw ApiException.forbidden("You can only change orders that belong to you");
        }
    }

    private static OrderStatus parseStatus(String raw) {
        try {
            return OrderStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT).replace('-', '_').replace(' ', '_'));
        } catch (IllegalArgumentException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Unknown status " + raw,
                    Map.of("allowed", List.of(OrderStatus.values())));
        }
    }

    public OrderView view(OrderRow o) {
        return new OrderView(o.id(), o.status(), o.total(), o.paymentStatus(), o.customerId(), o.restaurantId(),
                o.riderId(), json.read(o.itemsJson()), new LatLng(o.dropLat(), o.dropLng()), o.createdAt(), o.updatedAt());
    }
}
