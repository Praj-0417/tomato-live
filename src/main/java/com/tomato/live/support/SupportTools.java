package com.tomato.live.support;

import com.tomato.live.auth.CurrentUser;
import com.tomato.live.common.ApiException;
import com.tomato.live.rider.RiderPresence;
import com.tomato.live.order.OrderRepository;
import com.tomato.live.order.OrderRow;
import com.tomato.live.order.OrderService;
import com.tomato.live.tracking.TrackingService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Value;

/**
 * The only way the support assistant can learn anything: four read-only tools over
 * real data. Every tool re-checks that the caller may see the order, so a prompt like
 * "show me order X" for someone else's order fails inside the tool, not in the model.
 * Tool names are part of the contract: get_order, get_order_timeline,
 * get_rider_location, get_eta.
 */
@Component
public class SupportTools {

    public static final List<String> NAMES = List.of("get_order", "get_order_timeline", "get_rider_location", "get_eta");

    private final OrderRepository orders;
    private final OrderService orderService;
    private final RiderPresence presence;
    private final TrackingService tracking;
    private final long offlineAfterMillis;

    public SupportTools(OrderRepository orders, OrderService orderService, RiderPresence presence,
                        TrackingService tracking,
                        @Value("${app.location.offline-after-seconds:60}")
                        long offlineAfterSeconds) {
        this.orders = orders;
        this.orderService = orderService;
        this.presence = presence;
        this.tracking = tracking;
        this.offlineAfterMillis = offlineAfterSeconds * 1000;
    }

    /** Dispatches a tool call by name. Unknown tools are an error, never a guess. */
    public Map<String, Object> call(CurrentUser me, String name, UUID orderId) {
        return switch (name) {
            case "get_order" -> getOrder(me, orderId);
            case "get_order_timeline" -> getTimeline(me, orderId);
            case "get_rider_location" -> getRiderLocation(me, orderId);
            case "get_eta" -> getEta(me, orderId);
            default -> throw ApiException.badRequest("UNKNOWN_TOOL", "Unknown tool " + name);
        };
    }

    OrderRow load(CurrentUser me, UUID orderId) {
        OrderRow o = orders.find(orderId).orElseThrow(() -> ApiException.notFound("Order"));
        orderService.assertCanView(me, o);
        return o;
    }

    public Map<String, Object> getOrder(CurrentUser me, UUID orderId) {
        OrderRow o = load(me, orderId);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("order_id", o.id());
        m.put("status", o.status().name());
        m.put("payment_status", o.paymentStatus());
        m.put("total", o.total());
        m.put("rider_assigned", o.riderId() != null);
        m.put("created_at", o.createdAt());
        m.put("ready_at", o.readyAt());
        m.put("assigned_at", o.assignedAt());
        m.put("picked_up_at", o.pickedUpAt());
        m.put("delivered_at", o.deliveredAt());
        return m;
    }

    public Map<String, Object> getTimeline(CurrentUser me, UUID orderId) {
        load(me, orderId);
        List<Map<String, Object>> events = orders.events(orderId).stream().map(e -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", e.type());
            m.put("from_status", e.fromStatus());
            m.put("to_status", e.toStatus());
            m.put("at", e.createdAt());
            return m;
        }).toList();
        return Map.of("order_id", orderId, "events", events);
    }

    public Map<String, Object> getRiderLocation(CurrentUser me, UUID orderId) {
        OrderRow o = load(me, orderId);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("order_id", orderId);
        if (o.riderId() == null) {
            m.put("rider_assigned", false);
            return m;
        }
        m.put("rider_assigned", true);
        var loc = presence.location(o.riderId());
        long now = System.currentTimeMillis();
        if (loc.isEmpty()) {
            m.put("location_known", false);
            m.put("rider_online", false);
            return m;
        }
        long age = now - loc.get().tsMillis();
        m.put("location_known", true);
        m.put("lat", loc.get().lat());
        m.put("lng", loc.get().lng());
        m.put("seconds_since_last_ping", age / 1000);
        m.put("rider_online", age <= offlineAfterMillis);
        return m;
    }

    public Map<String, Object> getEta(CurrentUser me, UUID orderId) {
        OrderRow o = load(me, orderId);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("order_id", orderId);
        m.put("status", o.status().name());
        var eta = tracking.riderEta(o);
        if (eta.isEmpty()) {
            m.put("eta_available", false);
            m.put("reason", o.status().isTerminal() ? "order is " + o.status().name()
                    : o.riderId() == null ? "no rider assigned yet" : "rider location not known yet");
            return m;
        }
        m.put("eta_available", true);
        m.put("eta_seconds", eta.get().get("eta_seconds"));
        m.put("remaining_meters", eta.get().get("remaining_meters"));
        return m;
    }
}
