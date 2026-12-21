-- Money that arrives for (or was taken before) a cancelled order is not silently kept:
-- the order is flagged REFUND_REQUIRED for ops. Review finding M3.
ALTER TABLE orders DROP CONSTRAINT orders_payment_status_check;
ALTER TABLE orders ADD CONSTRAINT orders_payment_status_check
    CHECK (payment_status IN ('PENDING', 'PAID', 'REFUND_REQUIRED'));
