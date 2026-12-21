package com.tomato.live.dispatch;

import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Rider capacity counters and presence flags. */
@Repository
public class RiderRepository {

    /** Capacity snapshot used to pick candidates; re-checked under lock before offering. */
    public record Load(UUID id, int capacity, int activeOrders, int pendingOffers) {
        public boolean hasFreeSlot() {
            return activeOrders + pendingOffers < capacity;
        }
    }

    private final JdbcTemplate jdbc;

    public RiderRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Load> loads(Collection<UUID> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        return jdbc.query("""
                SELECT r.id, r.capacity, r.active_orders,
                       (SELECT count(*) FROM offers o
                        WHERE o.rider_id = r.id AND o.status = 'PENDING' AND o.expires_at > now()) AS pending
                FROM riders r WHERE r.id = ANY (?)""",
                (rs, i) -> new Load(rs.getObject("id", UUID.class), rs.getInt("capacity"), rs.getInt("active_orders"),
                        rs.getInt("pending")),
                (Object) ids.toArray(new UUID[0]));
    }

    /**
     * Locks the rider row, then counts pending offers in a separate statement. Under
     * READ COMMITTED each statement takes a fresh snapshot, so the count is taken after
     * the lock and sees offers committed by whoever held it before us.
     */
    public Load lockAndLoad(UUID id) {
        var row = jdbc.queryForMap("SELECT capacity, active_orders FROM riders WHERE id = ? FOR UPDATE", id);
        Integer pending = jdbc.queryForObject("""
                SELECT count(*)::int FROM offers WHERE rider_id = ? AND status = 'PENDING' AND expires_at > now()""",
                Integer.class, id);
        return new Load(id, (Integer) row.get("capacity"), (Integer) row.get("active_orders"), pending == null ? 0 : pending);
    }

    /** The capacity guard of the accept transaction. 0 rows = rider is full. */
    public int takeSlot(UUID id) {
        return jdbc.update("UPDATE riders SET active_orders = active_orders + 1 WHERE id = ? AND active_orders < capacity", id);
    }

    public void releaseSlot(UUID id) {
        jdbc.update("UPDATE riders SET active_orders = active_orders - 1 WHERE id = ? AND active_orders > 0", id);
    }

    public void markOnline(UUID id) {
        jdbc.update("UPDATE riders SET status = 'ONLINE', status_at = now() WHERE id = ? AND status <> 'ONLINE'", id);
    }

    public int markOffline(Collection<UUID> ids) {
        if (ids.isEmpty()) {
            return 0;
        }
        return jdbc.update("UPDATE riders SET status = 'OFFLINE', status_at = now() WHERE id = ANY (?) AND status <> 'OFFLINE'",
                (Object) ids.toArray(new UUID[0]));
    }

    public boolean exists(UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM riders WHERE id = ?)", Boolean.class, id));
    }
}
