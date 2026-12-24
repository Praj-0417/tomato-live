package com.tomato.live.tracking;

import com.tomato.live.auth.CurrentUser;
import com.tomato.live.common.ApiException;
import com.tomato.live.rider.RiderPresence;
import com.tomato.live.order.OrderRepository;
import com.tomato.live.order.OrderRow;
import com.tomato.live.order.OrderService;
import com.tomato.live.order.OrderStatus;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** Builds the tracking snapshot (status, rider position, ETA) and opens the stream. */
@Service
public class TrackingService {

    private final OrderRepository orders;
    private final OrderService orderService;
    private final RiderPresence presence;
    private final EtaCalculator eta;
    private final TrackingGateway gateway;

    public TrackingService(OrderRepository orders, OrderService orderService, RiderPresence presence, EtaCalculator eta,
                           TrackingGateway gateway) {
        this.orders = orders;
        this.orderService = orderService;
        this.presence = presence;
        this.eta = eta;
        this.gateway = gateway;
    }

    public SseEmitter subscribe(CurrentUser me, UUID orderId) {
        OrderRow o = orders.find(orderId).orElseThrow(() -> ApiException.notFound("Order"));
        orderService.assertCanView(me, o);
        return gateway.open(orderId, () -> snapshot(orders.find(orderId).orElse(o)));
    }

    public Map<String, Object> snapshot(OrderRow o) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("type", "snapshot");
        s.put("order_id", o.id());
        s.put("status", o.status());
        s.put("payment_status", o.paymentStatus());
        s.put("rider_id", o.riderId());
        s.put("rider_location", null);
        s.put("eta_seconds", null);
        riderEta(o).ifPresent(m -> s.putAll(m));
        return s;
    }

    /** Rider position and ETA when a rider is assigned and has reported a location. */
    public Optional<Map<String, Object>> riderEta(OrderRow o) {
        if (o.riderId() == null || o.status().isTerminal()) {
            return Optional.empty();
        }
        return presence.location(o.riderId()).map(loc -> {
            // a batched rider's other order changes the route, so plan over everything they carry
            List<EtaCalculator.Leg> legs = new ArrayList<>();
            legs.add(leg(o));
            for (OrderRow other : orders.findActiveForRider(o.riderId())) {
                if (!other.id().equals(o.id())) {
                    legs.add(leg(other));
                }
            }
            var e = eta.computeRoute(loc.lat(), loc.lng(), legs, loc.speedMps()).get(o.id());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("rider_location", Map.of("lat", loc.lat(), "lng", loc.lng(), "ts", loc.tsMillis()));
            m.put("eta_seconds", e.etaSeconds());
            m.put("remaining_meters", e.remainingMeters());
            m.put("speed_mps", e.speedMps());
            m.put("speed_source", e.speedSource());
            return m;
        });
    }

    private static EtaCalculator.Leg leg(OrderRow o) {
        return new EtaCalculator.Leg(o.id(), o.status() == OrderStatus.PICKED_UP, o.restaurantLat(), o.restaurantLng(),
                o.dropLat(), o.dropLng());
    }
}
