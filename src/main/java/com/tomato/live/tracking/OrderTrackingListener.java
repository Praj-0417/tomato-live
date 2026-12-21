package com.tomato.live.tracking;

import com.tomato.live.order.OrderEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Tracking's side of an order status change: update the Redis projection and push a
 * {@code status} event to SSE clients, only once the change has committed. A Redis failure
 * here is logged and never fails the already-committed request; the projection heals on the
 * rider's next ping (LocationService).
 */
@Component
class OrderTrackingListener {

    private static final Logger log = LoggerFactory.getLogger(OrderTrackingListener.class);

    private final TrackingState tracking;

    OrderTrackingListener(TrackingState tracking) {
        this.tracking = tracking;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    void onStatusChanged(OrderEvents.StatusChanged e) {
        try {
            tracking.statusChanged(e.orderId(), e.to(), e.riderId());
        } catch (RuntimeException ex) {
            log.error("Tracking update for order {} ({} -> {}) failed after commit", e.orderId(), e.from(), e.to(), ex);
        }
    }
}
