package com.tomato.live.rider;

import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;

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
     * Locks the rider row (or skips it if someone else holds it), then counts pending offers in a separate statement. Under
     * READ COMMITTED each statement takes a fresh snapshot, so the count is taken after
     * the lock and sees offers committed by whoever held it before us.
     */
    public Optional<Load> tryLockAndLoad(UUID id) {
        // SKIP LOCKED: if another worker or an accept holds this rider, move on to the next
        // candidate instead of waiting; two workers can then never deadlock on rider rows.
        var rows = jdbc.queryForList("SELECT capacity, active_orders FROM riders WHERE id = ? FOR UPDATE SKIP LOCKED", id);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        var row = rows.get(0);
        Integer pending = jdbc.queryForObject("""
                SELECT count(*)::int FROM offers WHERE rider_id = ? AND status = 'PENDING' AND expires_at > now()""",
                Integer.class, id);
        return Optional.of(new Load(id, (Integer) row.get("capacity"), (Integer) row.get("active_orders"),
                pending == null ? 0 : pending));
    }

    /** The capacity guard of the accept transaction. 0 rows = rider is full. */
    public int takeSlot(UUID id) {
        return jdbc.update("UPDATE riders SET active_orders = active_orders + 1 WHERE id = ? AND active_orders < capacity", id);
    }

    /** Returns false if the counter was already 0, which would mean drift; callers log it. */
    public boolean releaseSlot(UUID id) {
        return jdbc.update("UPDATE riders SET active_orders = active_orders - 1 WHERE id = ? AND active_orders > 0", id) == 1;
    }

    /**
     * Called only when Redis saw the rider come back after silence. Always bumps
     * {@code status_at}, so a sweep that removed the rider just before this ping cannot
     * flip the row back to OFFLINE afterwards (see {@link #markOffline}).
     */
    public void markOnline(UUID id) {
        jdbc.update("UPDATE riders SET status = 'ONLINE', status_at = now() WHERE id = ?", id);
    }

    /**
     * @param sweptAt when Redis dropped these riders; a rider who came back online after
     *                that (a ping raced the sweep) keeps its ONLINE row
     */
    public int markOffline(Collection<UUID> ids, Instant sweptAt) {
        if (ids.isEmpty()) {
            return 0;
        }
        return jdbc.update("UPDATE riders SET status = 'OFFLINE', status_at = now() "
                        + "WHERE id = ANY (?) AND status <> 'OFFLINE' AND status_at < ?",
                ids.toArray(new UUID[0]), Timestamp.from(sweptAt));
    }

    public boolean exists(UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM riders WHERE id = ?)", Boolean.class, id));
    }
}
