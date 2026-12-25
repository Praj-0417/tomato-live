package com.tomato.live.dispatch;

import com.tomato.live.rider.RiderRepository;
import com.tomato.live.auth.CurrentUser;
import com.tomato.live.auth.Role;
import com.tomato.live.common.AfterCommit;
import com.tomato.live.common.ApiException;
import com.tomato.live.common.Json;
import com.tomato.live.order.OrderRepository;
import com.tomato.live.order.OrderRow;
import com.tomato.live.tracking.TrackingState;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Rider offers and the accept transaction: the heart of "never two riders for one
 * order, never more than capacity for one rider".
 *
 * <p>Accept is ONE transaction of three conditional UPDATEs; any that touches 0 rows
 * aborts everything:
 * <ol>
 *   <li>offer: PENDING, this rider's, and {@code expires_at > now()} (DB clock) → ACCEPTED</li>
 *   <li>order: {@code rider_id IS NULL AND status = 'READY'} → rider_id = this rider</li>
 *   <li>rider: {@code active_orders < capacity} → active_orders + 1</li>
 * </ol>
 * Concurrent accepts serialise on the row locks those UPDATEs take; under READ
 * COMMITTED a waiting UPDATE re-evaluates its WHERE against the winner's committed
 * row, so the loser sees 0 rows. The unique partial index on accepted offers and the
 * CHECK (active_orders <= capacity) constraint back this up at the schema level.
 */
@Service
public class OfferService {

    private static final Logger log = LoggerFactory.getLogger(OfferService.class);

    private final OfferRepository offers;
    private final OrderRepository orders;
    private final RiderRepository riders;
    private final DispatchJobRepository jobs;
    private final TrackingState tracking;
    private final TransactionTemplate tx;
    private final Json json;

    public OfferService(OfferRepository offers, OrderRepository orders, RiderRepository riders,
                        DispatchJobRepository jobs, TrackingState tracking, TransactionTemplate tx, Json json) {
        this.offers = offers;
        this.orders = orders;
        this.riders = riders;
        this.jobs = jobs;
        this.tracking = tracking;
        this.tx = tx;
        this.json = json;
    }

    /** {@code offer_id} and {@code order_id} as the brief names them; the rest is extra context. */
    /**
     * Exactly the brief's test-hook shape, {@code {"offer_id", "order_id"}}: the brief says to keep
     * its hooks exactly, so the batch kind and expiry stay in the database and the order timeline
     * (owner's decision, QA BUG-09).
     */
    public record OfferSummary(UUID offerId, UUID orderId) {
    }

    public List<OfferSummary> pending(CurrentUser me, UUID riderId) {
        assertSelfOrAdmin(me, riderId);
        return offers.pendingForRider(riderId).stream().map(p -> new OfferSummary(p.offerId(), p.orderId())).toList();
    }

    public Map<String, Object> accept(CurrentUser me, UUID riderId, UUID offerId) {
        if (!me.is(Role.RIDER) || !me.id().equals(riderId)) {
            throw ApiException.forbidden("Riders can only accept their own offers");
        }
        MDC.put("rider_id", riderId.toString());
        MDC.put("offer_id", offerId.toString());
        try {
            return tx.execute(s -> acceptInTx(riderId, offerId));
        } catch (ApiException e) {
            if ("RIDER_AT_CAPACITY".equals(e.code())) {
                // the accept rolled back; free the order for the next rider straight away
                tx.executeWithoutResult(s -> {
                    if (offers.reject(offerId, riderId) == 1) {
                        offers.find(offerId).ifPresent(o -> jobs.wakeNow(o.orderId()));
                    }
                });
            }
            throw e;
        } finally {
            MDC.remove("rider_id");
            MDC.remove("offer_id");
            MDC.remove("order_id");
        }
    }

    private Map<String, Object> acceptInTx(UUID riderId, UUID offerId) {
        UUID orderId;
        try {
            orderId = offers.acceptIfLive(offerId, riderId).orElse(null);
        } catch (DuplicateKeyException e) {
            // offers_one_accepted_per_order: another rider's offer for this order is already ACCEPTED
            throw ApiException.conflict("ORDER_ALREADY_ASSIGNED", "This order is no longer available");
        }
        if (orderId == null) {
            throw explainOfferFailure(riderId, offerId);
        }
        MDC.put("order_id", orderId.toString());
        int assigned = orders.assignRider(orderId, riderId);
        if (assigned == 0) {
            OrderRow current = orders.find(orderId).orElseThrow();
            if (current.riderId() == null) {
                throw ApiException.conflict("ORDER_NOT_AVAILABLE", "The order is " + current.status() + " and can no longer be assigned");
            }
            throw ApiException.conflict("ORDER_ALREADY_ASSIGNED", "This order is no longer available");
        }
        if (riders.takeSlot(riderId) == 0) {
            throw ApiException.conflict("RIDER_AT_CAPACITY", "You are already carrying as many orders as you can");
        }
        jobs.closeForOrder(orderId, "DONE");
        orders.addEvent(orderId, "RIDER_ASSIGNED", null, null, riderId, Role.RIDER.name(),
                json.write(Map.of("offer_id", offerId)));
        OrderRow order = orders.find(orderId).orElseThrow();
        AfterCommit.run(() -> tracking.riderAssigned(order, riderId));
        log.info("Offer {} accepted: order {} assigned to rider {}", offerId, orderId, riderId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("offer_id", offerId);
        body.put("order_id", orderId);
        body.put("rider_id", riderId);
        body.put("status", "ACCEPTED");
        body.put("order_status", order.status());
        return body;
    }

    /** Works out which guard failed, for a precise 404/409 code. */
    private ApiException explainOfferFailure(UUID riderId, UUID offerId) {
        var offer = offers.find(offerId).orElse(null);
        if (offer == null || !offer.riderId().equals(riderId)) {
            return new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "No such offer for this rider");
        }
        return switch (offer.status()) {
            case "ACCEPTED" -> ApiException.conflict("OFFER_ALREADY_ACCEPTED", "You already accepted this offer");
            case "CANCELLED" -> ApiException.conflict("ORDER_NOT_AVAILABLE", "The order was cancelled");
            case "REJECTED" -> ApiException.conflict("OFFER_REJECTED", "You rejected this offer");
            default -> new ApiException(HttpStatus.CONFLICT, "OFFER_EXPIRED",
                    "The 30 second window to accept this offer has passed", Map.of("expired_at", offer.expiresAt()));
        };
    }

    public Map<String, Object> reject(CurrentUser me, UUID riderId, UUID offerId) {
        if (!me.is(Role.RIDER) || !me.id().equals(riderId)) {
            throw ApiException.forbidden("Riders can only reject their own offers");
        }
        return tx.execute(s -> {
            if (offers.reject(offerId, riderId) == 0) {
                throw explainOfferFailure(riderId, offerId);
            }
            var offer = offers.find(offerId).orElseThrow();
            jobs.wakeNow(offer.orderId());
            orders.addEvent(offer.orderId(), "OFFER_REJECTED", null, null, riderId, Role.RIDER.name(),
                    json.write(Map.of("offer_id", offerId)));
            return Map.of("offer_id", offerId, "order_id", offer.orderId(), "status", "REJECTED");
        });
    }

    private static void assertSelfOrAdmin(CurrentUser me, UUID riderId) {
        if (!(me.isAdmin() || (me.is(Role.RIDER) && me.id().equals(riderId)))) {
            throw ApiException.forbidden("Riders can only see their own offers");
        }
    }
}
