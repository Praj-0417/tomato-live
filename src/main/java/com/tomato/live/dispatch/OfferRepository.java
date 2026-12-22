package com.tomato.live.dispatch;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Offers: one order offered to one rider for 30 seconds. */
@Repository
public class OfferRepository {

    public record OfferRow(UUID id, UUID orderId, UUID riderId, String status, OffsetDateTime expiresAt,
                           boolean expired) {
    }

    private final JdbcTemplate jdbc;

    public OfferRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(UUID id, UUID orderId, UUID riderId, double distanceM, int ttlSeconds) {
        insert(id, orderId, riderId, distanceM, ttlSeconds, "SOLO", null, null);
    }

    public void insert(UUID id, UUID orderId, UUID riderId, double distanceM, int ttlSeconds, String kind,
                       UUID batchedWith, String surge) {
        jdbc.update("""
                INSERT INTO offers (id, order_id, rider_id, status, distance_m, expires_at, kind, batched_with, surge)
                VALUES (?, ?, ?, 'PENDING', ?, now() + make_interval(secs => ?), ?, ?, ?)""",
                id, orderId, riderId, distanceM, ttlSeconds, kind, batchedWith, surge);
    }

    public Optional<OfferRow> find(UUID id) {
        return jdbc.query("SELECT *, expires_at <= now() AS is_expired FROM offers WHERE id = ?", (rs, i) -> new OfferRow(
                rs.getObject("id", UUID.class), rs.getObject("order_id", UUID.class), rs.getObject("rider_id", UUID.class),
                rs.getString("status"), rs.getObject("expires_at", OffsetDateTime.class), rs.getBoolean("is_expired")), id)
                .stream().findFirst();
    }

    /** A live (pending, unexpired) offer for the order, if any. */
    public Optional<OffsetDateTime> livePendingExpiry(UUID orderId) {
        return jdbc.query("""
                SELECT expires_at FROM offers WHERE order_id = ? AND status = 'PENDING' AND expires_at > now()""",
                (rs, i) -> rs.getObject("expires_at", OffsetDateTime.class), orderId).stream().findFirst();
    }

    /** Pending offers past their deadline become EXPIRED. Returns affected order ids. */
    public List<UUID> expireDue(int limit) {
        return jdbc.query("""
                UPDATE offers SET status = 'EXPIRED', responded_at = now()
                WHERE id IN (SELECT id FROM offers WHERE status = 'PENDING' AND expires_at <= now()
                             ORDER BY expires_at LIMIT ? FOR UPDATE SKIP LOCKED)
                RETURNING order_id""", (rs, i) -> rs.getObject("order_id", UUID.class), limit);
    }

    public int expireDueForOrder(UUID orderId) {
        return jdbc.update("""
                UPDATE offers SET status = 'EXPIRED', responded_at = now()
                WHERE order_id = ? AND status = 'PENDING' AND expires_at <= now()""", orderId);
    }

    public int cancelPendingForOrder(UUID orderId) {
        return jdbc.update("""
                UPDATE offers SET status = 'CANCELLED', responded_at = now()
                WHERE order_id = ? AND status = 'PENDING'""", orderId);
    }

    /**
     * The first guard of the accept transaction: only a PENDING, unexpired offer that
     * belongs to this rider can be accepted. expires_at is compared with the DB clock.
     */
    public Optional<UUID> acceptIfLive(UUID offerId, UUID riderId) {
        return jdbc.query("""
                UPDATE offers SET status = 'ACCEPTED', responded_at = now()
                WHERE id = ? AND rider_id = ? AND status = 'PENDING' AND expires_at > now()
                RETURNING order_id""", (rs, i) -> rs.getObject("order_id", UUID.class), offerId, riderId)
                .stream().findFirst();
    }

    public int reject(UUID offerId, UUID riderId) {
        return jdbc.update("""
                UPDATE offers SET status = 'REJECTED', responded_at = now()
                WHERE id = ? AND rider_id = ? AND status = 'PENDING'""", offerId, riderId);
    }

    /** Riders already offered this order (any outcome), used to move on to the next rider. */
    public Set<UUID> ridersTried(UUID orderId) {
        return Set.copyOf(jdbc.queryForList("SELECT DISTINCT rider_id FROM offers WHERE order_id = ?", UUID.class, orderId));
    }

    public record PendingForRider(UUID offerId, UUID orderId, String kind, UUID batchedWith, OffsetDateTime expiresAt) {
    }

    public List<PendingForRider> pendingForRider(UUID riderId) {
        return jdbc.query("""
                SELECT id, order_id, kind, batched_with, expires_at FROM offers
                WHERE rider_id = ? AND status = 'PENDING' AND expires_at > now()
                ORDER BY created_at""",
                (rs, i) -> new PendingForRider(rs.getObject("id", UUID.class), rs.getObject("order_id", UUID.class),
                        rs.getString("kind"), rs.getObject("batched_with", UUID.class),
                        rs.getObject("expires_at", OffsetDateTime.class)),
                riderId);
    }
}
