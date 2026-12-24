package com.tomato.live.support;

import com.tomato.live.order.OrderRow;
import com.tomato.live.order.OrderStatus;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Rule-based delay classifier for ops. Deterministic and explainable: each rule looks
 * at the order's current stage and how long it has been stuck there. Checked in
 * pipeline order, so the first stage that is late is the reason.
 */
@Component
public class DelayClassifier {

    public record Classification(DelayReason reason, boolean delayed, String explanation, Map<String, Object> evidence) {
    }

    /** Facts beyond the order row that the rules need. */
    public record Context(List<String> eventTypes, Boolean riderOnline, int readyUnassignedBacklog,
                          OffsetDateTime paidAt, OffsetDateTime acceptedAt, OffsetDateTime now) {
    }

    private final SupportProperties props;

    public DelayClassifier(SupportProperties props) {
        this.props = props;
    }

    public Classification classify(OrderRow o, Context c) {
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("status", o.status().name());
        ev.put("payment_status", o.paymentStatus());
        if (o.status().isTerminal()) {
            return new Classification(DelayReason.NONE, false, "Order is " + o.status().name(), ev);
        }
        OffsetDateTime now = c.now();
        switch (o.status()) {
            case PLACED -> {
                if (!o.isPaid()) {
                    Duration waited = Duration.between(o.createdAt(), now);
                    ev.put("minutes_since_placed", waited.toMinutes());
                    return new Classification(DelayReason.PAYMENT_PENDING, waited.compareTo(props.paymentGrace()) > 0,
                            "Payment has not been confirmed yet, so the restaurant cannot accept the order", ev);
                }
                Duration waited = Duration.between(c.paidAt() == null ? o.createdAt() : c.paidAt(), now);
                ev.put("minutes_waiting_for_restaurant", waited.toMinutes());
                boolean late = waited.compareTo(props.acceptSla()) > 0;
                return new Classification(late ? DelayReason.RESTAURANT_SLOW : DelayReason.NONE, late,
                        late ? "The restaurant has not accepted the paid order yet" : "Waiting for the restaurant to accept", ev);
            }
            case ACCEPTED -> {
                Duration prep = Duration.between(c.acceptedAt() == null ? o.updatedAt() : c.acceptedAt(), now);
                ev.put("minutes_in_preparation", prep.toMinutes());
                boolean late = prep.compareTo(props.prepSla()) > 0;
                return new Classification(late ? DelayReason.RESTAURANT_SLOW : DelayReason.NONE, late,
                        late ? "Food preparation is taking longer than usual" : "The restaurant is preparing the food", ev);
            }
            case READY -> {
                if (o.riderId() == null) {
                    Duration waited = Duration.between(o.readyAt() == null ? o.updatedAt() : o.readyAt(), now);
                    ev.put("minutes_waiting_for_rider", waited.toMinutes());
                    ev.put("ready_unassigned_backlog", c.readyUnassignedBacklog());
                    boolean noRiderEvents = c.eventTypes().contains("NO_RIDER_AVAILABLE");
                    ev.put("dispatch_found_no_rider", noRiderEvents);
                    boolean late = waited.compareTo(props.assignSla()) > 0 || noRiderEvents;
                    if (!late) {
                        return new Classification(DelayReason.NONE, false, "Looking for a rider", ev);
                    }
                    if (c.readyUnassignedBacklog() >= props.highDemandBacklog()) {
                        return new Classification(DelayReason.HIGH_DEMAND, true,
                                "Many orders are waiting for riders right now", ev);
                    }
                    return new Classification(DelayReason.NO_RIDER_AVAILABLE, true,
                            "No free rider has been found near the restaurant yet", ev);
                }
                return riderStage(o, c, ev, o.assignedAt(), props.pickupSla(), "minutes_since_assigned",
                        "Rider is on the way to the restaurant", "The rider is taking longer than usual to pick up the order");
            }
            case PICKED_UP -> {
                return riderStage(o, c, ev, o.pickedUpAt(), props.deliverySla(), "minutes_since_picked_up",
                        "Rider is on the way to you", "Delivery is taking longer than usual");
            }
            default -> {
                return new Classification(DelayReason.NONE, false, "", ev);
            }
        }
    }

    /** With a rider: offline first (the likely cause), then how long this stage has taken (QA BUG-06). */
    private Classification riderStage(OrderRow o, Context c, Map<String, Object> ev, OffsetDateTime stageStart,
                                      Duration sla, String evidenceKey, String onTrack, String late) {
        ev.put("rider_online", c.riderOnline());
        if (Boolean.FALSE.equals(c.riderOnline())) {
            return new Classification(DelayReason.RIDER_OFFLINE, true,
                    "The rider's app has stopped sending location updates", ev);
        }
        OffsetDateTime start = stageStart == null ? o.updatedAt() : stageStart;
        Duration taken = Duration.between(start, c.now());
        ev.put(evidenceKey, taken.toMinutes());
        if (taken.compareTo(sla) > 0) {
            return new Classification(DelayReason.RIDER_DELAYED, true, late, ev);
        }
        return new Classification(DelayReason.NONE, false, onTrack, ev);
    }

    static boolean isActive(OrderStatus s) {
        return !s.isTerminal();
    }
}
