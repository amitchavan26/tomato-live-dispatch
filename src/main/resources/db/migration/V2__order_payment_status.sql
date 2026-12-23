-- V2__order_payment_status.sql
-- Add payment_status and idempotency request_hash to orders

ALTER TABLE orders
    ADD COLUMN payment_status VARCHAR(20) NOT NULL DEFAULT 'PENDING'
        CHECK (payment_status IN ('PENDING', 'SUCCEEDED')),
    ADD COLUMN request_hash VARCHAR(64);

-- Reconcile any existing orders that already have a successful payment event
UPDATE orders o
SET payment_status = 'SUCCEEDED'
WHERE EXISTS (
    SELECT 1 FROM payment_events pe
    WHERE pe.order_id = o.id
      AND pe.event_type = 'payment.succeeded'
);

CREATE INDEX idx_orders_payment_status ON orders(payment_status);
