package com.tomato.live.dispatch;

import com.tomato.live.order.OrderEvents;
import com.tomato.live.rider.RiderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Dispatch's side of an order status change. Runs synchronously inside the order's
 * transaction (plain {@code @EventListener}), so a job, offer or rider-slot change commits
 * or rolls back with the status change itself.
 */
@Component
class OrderLifecycleListener {

    private static final Logger log = LoggerFactory.getLogger(OrderLifecycleListener.class);

    private final DispatchJobRepository jobs;
    private final OfferRepository offers;
    private final RiderRepository riders;

    OrderLifecycleListener(DispatchJobRepository jobs, OfferRepository offers, RiderRepository riders) {
        this.jobs = jobs;
        this.offers = offers;
        this.riders = riders;
    }

    /** Before the order row is touched: lock and cancel our offers first (offers → orders). */
    @EventListener
    void onCancelling(OrderEvents.Cancelling e) {
        offers.cancelPendingForOrder(e.orderId());
    }

    @EventListener
    void onStatusChanged(OrderEvents.StatusChanged e) {
        switch (e.to()) {
            case READY -> jobs.enqueue(e.orderId());
            case DELIVERED -> releaseSlot(e);
            case CANCELLED -> {
                // a worker may have committed an offer between the first sweep and the order CAS
                offers.cancelPendingForOrder(e.orderId());
                jobs.closeForOrder(e.orderId(), "CANCELLED");
                if (e.riderId() != null) {
                    releaseSlot(e);
                }
            }
            default -> {
            }
        }
    }

    private void releaseSlot(OrderEvents.StatusChanged e) {
        if (!riders.releaseSlot(e.riderId())) {
            log.error("Capacity counter drift: rider {} had active_orders = 0 when order {} ended", e.riderId(), e.orderId());
        }
    }
}
