package com.tomato.live.order;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Explicit SQL for orders and their event timeline. */
@Repository
public class OrderRepository {

    private static final String SELECT = """
            SELECT o.*, r.lat AS r_lat, r.lng AS r_lng
            FROM orders o JOIN restaurants r ON r.id = o.restaurant_id
            """;

    private final JdbcTemplate jdbc;

    public OrderRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(UUID id, UUID customerId, UUID restaurantId, BigDecimal total, String itemsJson, double dropLat,
                       double dropLng) {
        jdbc.update("""
                INSERT INTO orders (id, customer_id, restaurant_id, status, total, items, drop_lat, drop_lng)
                VALUES (?, ?, ?, 'PLACED', ?, ?::jsonb, ?, ?)""",
                id, customerId, restaurantId, total, itemsJson, dropLat, dropLng);
    }

    public Optional<OrderRow> find(UUID id) {
        return jdbc.query(SELECT + " WHERE o.id = ?", OrderRepository::map, id).stream().findFirst();
    }

    /** Locks the order row for the rest of the transaction (dispatch worker). */
    public Optional<OrderRow> findForUpdate(UUID id) {
        return jdbc.query(SELECT + " WHERE o.id = ? FOR UPDATE OF o", OrderRepository::map, id).stream().findFirst();
    }

    public List<OrderRow> findForUser(String column, UUID userId, int limit) {
        // column is one of three fixed names chosen by the service, never user input
        if (!List.of("customer_id", "restaurant_id", "rider_id").contains(column)) {
            throw new IllegalArgumentException(column);
        }
        return jdbc.query(SELECT + " WHERE o." + column + " = ? ORDER BY o.created_at DESC LIMIT ?",
                OrderRepository::map, userId, limit);
    }

    public List<OrderRow> findAll(int limit) {
        return jdbc.query(SELECT + " ORDER BY o.created_at DESC LIMIT ?", OrderRepository::map, limit);
    }

    /**
     * Compare-and-set status change. Returns the rider_id after the update, or empty if
     * the row was not in the expected state (someone else moved it first).
     *
     * @param requirePaid    add "AND payment_status = 'PAID'"
     * @param requiredRider  add "AND rider_id = ?" (rider acting on their own order)
     * @param requireRider   add "AND rider_id IS NOT NULL"
     */
    /** A successful compare-and-set; {@code riderId} is the assigned rider at that moment, or null. */
    public record Transitioned(UUID riderId) {
    }

    public Optional<Transitioned> transition(UUID id, OrderStatus from, OrderStatus to, boolean requirePaid,
                                               UUID requiredRider, boolean requireRider) {
        StringBuilder sql = new StringBuilder("UPDATE orders SET status = ?, updated_at = now()");
        if (to.timestampColumn() != null) {
            sql.append(", ").append(to.timestampColumn()).append(" = now()");
        }
        sql.append(" WHERE id = ? AND status = ?");
        List<Object> args = new ArrayList<>(List.of(to.name(), id, from.name()));
        if (requirePaid) {
            sql.append(" AND payment_status = 'PAID'");
        }
        if (requiredRider != null) {
            sql.append(" AND rider_id = ?");
            args.add(requiredRider);
        }
        if (requireRider) {
            sql.append(" AND rider_id IS NOT NULL");
        }
        sql.append(" RETURNING rider_id");
        List<Transitioned> rows = jdbc.query(sql.toString(),
                (rs, i) -> new Transitioned(rs.getObject("rider_id", UUID.class)), args.toArray());
        return rows.stream().findFirst();
    }

    /** A rider may read an order while holding a live (pending, unexpired) offer for it. */
    public boolean riderHasLiveOffer(UUID riderId, UUID orderId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM offers
                               WHERE rider_id = ? AND order_id = ? AND status = 'PENDING' AND expires_at > now())""",
                Boolean.class, riderId, orderId));
    }

    /** A cancelled order that was already paid owes the customer a refund. @return true if flagged */
    public boolean flagRefundIfPaid(UUID id) {
        return jdbc.update("UPDATE orders SET payment_status = 'REFUND_REQUIRED', updated_at = now() "
                + "WHERE id = ? AND status = 'CANCELLED' AND payment_status = 'PAID'", id) == 1;
    }

    /** The order guard of the accept transaction. 0 rows = already assigned or no longer READY. */
    public int assignRider(UUID orderId, UUID riderId) {
        return jdbc.update("""
                UPDATE orders SET rider_id = ?, assigned_at = now(), updated_at = now()
                WHERE id = ? AND rider_id IS NULL AND status = 'READY'""", riderId, orderId);
    }

    /** Orders a rider is currently carrying (uses orders_rider_active_idx). */
    public List<OrderRow> findActiveForRider(UUID riderId) {
        return jdbc.query(SELECT + " WHERE o.rider_id = ? AND o.status IN ('READY', 'PICKED_UP')",
                OrderRepository::map, riderId);
    }

    /** READY orders already assigned to one of these riders (not picked up yet): batching partners. */
    public List<OrderRow> findReadyAssignedTo(Collection<UUID> riderIds) {
        if (riderIds.isEmpty()) {
            return List.of();
        }
        return jdbc.query(SELECT + " WHERE o.status = 'READY' AND o.rider_id = ANY (?)", OrderRepository::map,
                (Object) riderIds.toArray(new UUID[0]));
    }

    /** READY orders already assigned (not picked up) whose restaurant is inside a lat/lng box: batch partners. */
    public List<OrderRow> findReadyAssignedNear(double lat, double lng, double radiusKm) {
        double dLat = radiusKm / 111.0;
        double dLng = radiusKm / (111.0 * Math.max(0.1, Math.cos(Math.toRadians(lat))));
        return jdbc.query(SELECT + """
                 WHERE o.status = 'READY' AND o.rider_id IS NOT NULL
                   AND r.lat BETWEEN ? AND ? AND r.lng BETWEEN ? AND ?
                 LIMIT 50""", OrderRepository::map, lat - dLat, lat + dLat, lng - dLng, lng + dLng);
    }

    /** READY orders still waiting for a rider whose restaurant is inside a lat/lng box (surge demand). */
    public int readyUnassignedNear(double lat, double lng, double radiusKm) {
        double dLat = radiusKm / 111.0;
        double dLng = radiusKm / (111.0 * Math.max(0.1, Math.cos(Math.toRadians(lat))));
        Integer n = jdbc.queryForObject("""
                SELECT count(*) FROM orders o JOIN restaurants r ON r.id = o.restaurant_id
                WHERE o.status = 'READY' AND o.rider_id IS NULL
                  AND r.lat BETWEEN ? AND ? AND r.lng BETWEEN ? AND ?""", Integer.class,
                lat - dLat, lat + dLat, lng - dLng, lng + dLng);
        return n == null ? 0 : n;
    }

    /** Non-terminal orders, oldest first (ops delay view). */
    public List<OrderRow> findActive(int limit) {
        return jdbc.query(SELECT + " WHERE o.status NOT IN ('DELIVERED', 'CANCELLED') ORDER BY o.created_at LIMIT ?",
                OrderRepository::map, limit);
    }

    /** Events for many orders in one query (avoids N+1 in the delay view). */
    public Map<UUID, List<EventRow>> eventsFor(Collection<UUID> orderIds) {
        Map<UUID, List<EventRow>> out = new HashMap<>();
        if (orderIds.isEmpty()) {
            return out;
        }
        jdbc.query("SELECT * FROM order_events WHERE order_id = ANY (?) ORDER BY id", rs -> {
            UUID id = rs.getObject("order_id", UUID.class);
            out.computeIfAbsent(id, k -> new ArrayList<>()).add(new EventRow(rs.getLong("id"), rs.getString("type"),
                    rs.getString("from_status"), rs.getString("to_status"), rs.getObject("actor_id", UUID.class),
                    rs.getString("actor_role"), rs.getString("data"), rs.getObject("created_at", OffsetDateTime.class)));
        }, (Object) orderIds.toArray(new UUID[0]));
        return out;
    }

    public int readyUnassignedCount() {
        Integer n = jdbc.queryForObject("SELECT count(*)::int FROM orders WHERE status = 'READY' AND rider_id IS NULL",
                Integer.class);
        return n == null ? 0 : n;
    }

    public void addEvent(UUID orderId, String type, OrderStatus from, OrderStatus to, UUID actorId, String actorRole,
                         String dataJson) {
        jdbc.update("""
                INSERT INTO order_events (order_id, type, from_status, to_status, actor_id, actor_role, data)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)""",
                orderId, type, from == null ? null : from.name(), to == null ? null : to.name(), actorId, actorRole,
                dataJson == null ? "{}" : dataJson);
    }

    public record EventRow(long id, String type, String fromStatus, String toStatus, UUID actorId, String actorRole,
                           String dataJson, OffsetDateTime createdAt) {
    }

    public List<EventRow> events(UUID orderId) {
        return jdbc.query("SELECT * FROM order_events WHERE order_id = ? ORDER BY id", (rs, i) -> new EventRow(
                rs.getLong("id"), rs.getString("type"), rs.getString("from_status"), rs.getString("to_status"),
                rs.getObject("actor_id", UUID.class), rs.getString("actor_role"), rs.getString("data"),
                rs.getObject("created_at", OffsetDateTime.class)), orderId);
    }

    public boolean restaurantExists(UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM restaurants WHERE id = ?)",
                Boolean.class, id));
    }

    public Optional<double[]> restaurantLocation(UUID id) {
        return jdbc.query("SELECT lat, lng FROM restaurants WHERE id = ?",
                (rs, i) -> new double[]{rs.getDouble("lat"), rs.getDouble("lng")}, id).stream().findFirst();
    }

    public static OrderRow map(ResultSet rs, int i) throws SQLException {
        return new OrderRow(
                rs.getObject("id", UUID.class),
                rs.getObject("customer_id", UUID.class),
                rs.getObject("restaurant_id", UUID.class),
                rs.getObject("rider_id", UUID.class),
                OrderStatus.valueOf(rs.getString("status")),
                rs.getString("payment_status"),
                rs.getBigDecimal("total"),
                rs.getString("items"),
                rs.getDouble("drop_lat"),
                rs.getDouble("drop_lng"),
                rs.getDouble("r_lat"),
                rs.getDouble("r_lng"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class),
                rs.getObject("ready_at", OffsetDateTime.class),
                rs.getObject("assigned_at", OffsetDateTime.class),
                rs.getObject("picked_up_at", OffsetDateTime.class),
                rs.getObject("delivered_at", OffsetDateTime.class));
    }
}
