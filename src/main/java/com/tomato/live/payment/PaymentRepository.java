package com.tomato.live.payment;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Payment SQL: event dedupe and the order's payment status. */
@Repository
public class PaymentRepository {

    private final JdbcTemplate jdbc;

    public PaymentRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** @return false if this event id was already recorded (a replay) */
    public boolean recordEvent(String eventId, UUID orderId, String type, BigDecimal amount) {
        return jdbc.update("""
                INSERT INTO payment_events (event_id, order_id, type, amount) VALUES (?, ?, ?, ?)
                ON CONFLICT (event_id) DO NOTHING""", eventId, orderId, type, amount) == 1;
    }

    /**
     * PENDING → PAID, or → REFUND_REQUIRED if the order is already CANCELLED. The row lock this
     * UPDATE takes serialises it with a concurrent cancel's compare-and-set.
     *
     * @return the new payment status, or empty if the order was not PENDING (already paid)
     */
    public Optional<String> markPaidOrRefundRequired(UUID orderId) {
        return jdbc.query("""
                UPDATE orders
                SET payment_status = CASE WHEN status = 'CANCELLED' THEN 'REFUND_REQUIRED' ELSE 'PAID' END,
                    updated_at = now()
                WHERE id = ? AND payment_status = 'PENDING'
                RETURNING payment_status""", (rs, i) -> rs.getString(1), orderId).stream().findFirst();
    }
}
