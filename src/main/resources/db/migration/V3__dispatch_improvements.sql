-- V3__dispatch_improvements.sql
-- Support CANCELLED dispatch offers, attempt cycles, dispatch backoff, one ACCEPTED offer per order, and lookup indexes

ALTER TABLE orders
    ADD COLUMN dispatch_cycle INT NOT NULL DEFAULT 1 CHECK (dispatch_cycle >= 1),
    ADD COLUMN next_dispatch_at TIMESTAMPTZ;

ALTER TABLE dispatch_offers
    ADD COLUMN attempt_cycle INT NOT NULL DEFAULT 1 CHECK (attempt_cycle >= 1);

ALTER TABLE dispatch_offers
    DROP CONSTRAINT IF EXISTS dispatch_offers_status_check;

ALTER TABLE dispatch_offers
    ADD CONSTRAINT dispatch_offers_status_check
        CHECK (status IN ('PENDING', 'ACCEPTED', 'EXPIRED', 'REJECTED', 'CANCELLED'));

-- At most one ACCEPTED offer per order
CREATE UNIQUE INDEX uq_dispatch_offers_one_accepted_per_order
    ON dispatch_offers(order_id)
    WHERE status = 'ACCEPTED';

-- Active pending offers for a rider
CREATE INDEX idx_dispatch_offers_rider_pending
    ON dispatch_offers(rider_id, expires_at)
    WHERE status = 'PENDING';

-- Expired pending offers scan
CREATE INDEX idx_dispatch_offers_pending_expires_at
    ON dispatch_offers(expires_at)
    WHERE status = 'PENDING';

-- Previous offer attempts per order and cycle
CREATE INDEX idx_dispatch_offers_order_cycle_status
    ON dispatch_offers(order_id, attempt_cycle, status);

-- READY orders without an assigned rider eligible for dispatch/recovery
CREATE INDEX idx_orders_ready_unassigned
    ON orders(next_dispatch_at, created_at)
    WHERE status = 'READY' AND rider_id IS NULL;
