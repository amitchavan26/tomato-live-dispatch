-- V1__initial_schema.sql
-- Initial schema for Tomato Live order dispatch and tracking backend

-- Enable UUID extension
CREATE EXTENSION IF NOT EXISTS "uuid-ossp";

-- ============================================================
-- users: base table for all roles (customer, restaurant, rider, admin)
-- ============================================================
CREATE TABLE users (
    id              UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    email           VARCHAR(255) NOT NULL UNIQUE,
    password_hash   VARCHAR(255) NOT NULL,
    role            VARCHAR(20) NOT NULL CHECK (role IN ('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN')),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_users_email ON users(email);
CREATE INDEX idx_users_role ON users(role);

-- ============================================================
-- restaurants: restaurant profile (extends users)
-- ============================================================
CREATE TABLE restaurants (
    id              UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    user_id         UUID NOT NULL UNIQUE REFERENCES users(id) ON DELETE CASCADE,
    name            VARCHAR(255) NOT NULL,
    address         VARCHAR(500),
    latitude        DOUBLE PRECISION,
    longitude       DOUBLE PRECISION,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_restaurants_user_id ON restaurants(user_id);
CREATE INDEX idx_restaurants_location ON restaurants(latitude, longitude);

-- ============================================================
-- riders: rider profile with capacity tracking (extends users)
-- ============================================================
CREATE TABLE riders (
    id              UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    user_id         UUID NOT NULL UNIQUE REFERENCES users(id) ON DELETE CASCADE,
    capacity        INT NOT NULL DEFAULT 2 CHECK (capacity > 0),
    active_orders   INT NOT NULL DEFAULT 0 CHECK (active_orders >= 0 AND active_orders <= capacity),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_riders_user_id ON riders(user_id);
CREATE INDEX idx_riders_active_orders ON riders(active_orders);

-- ============================================================
-- orders: core order table
-- ============================================================
CREATE TABLE orders (
    id                      UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    customer_id             UUID NOT NULL REFERENCES users(id) ON DELETE RESTRICT,
    restaurant_id           UUID NOT NULL REFERENCES restaurants(id) ON DELETE RESTRICT,
    rider_id                UUID REFERENCES riders(id) ON DELETE SET NULL,
    status                  VARCHAR(20) NOT NULL DEFAULT 'PLACED'
                                CHECK (status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
    total_amount            NUMERIC(19,2) NOT NULL CHECK (total_amount >= 0),
    idempotency_key         VARCHAR(255) NOT NULL,
    customer_latitude       DOUBLE PRECISION,
    customer_longitude      DOUBLE PRECISION,
    created_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Unique constraint: same customer + same idempotency_key = same order
CREATE UNIQUE INDEX uq_orders_customer_idempotency ON orders(customer_id, idempotency_key);

CREATE INDEX idx_orders_customer_id ON orders(customer_id);
CREATE INDEX idx_orders_restaurant_id ON orders(restaurant_id);
CREATE INDEX idx_orders_rider_id ON orders(rider_id);
CREATE INDEX idx_orders_status ON orders(status);
CREATE INDEX idx_orders_created_at ON orders(created_at);

-- ============================================================
-- dispatch_offers: offers sent to riders for orders
-- ============================================================
CREATE TABLE dispatch_offers (
    id              UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    order_id        UUID NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    rider_id        UUID NOT NULL REFERENCES riders(id) ON DELETE CASCADE,
    status          VARCHAR(20) NOT NULL DEFAULT 'PENDING'
                        CHECK (status IN ('PENDING', 'ACCEPTED', 'EXPIRED', 'REJECTED')),
    expires_at      TIMESTAMPTZ NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Partial unique index: only ONE pending offer per order at a time
CREATE UNIQUE INDEX uq_dispatch_offers_one_pending_per_order
    ON dispatch_offers(order_id)
    WHERE status = 'PENDING';

CREATE INDEX idx_dispatch_offers_order_id ON dispatch_offers(order_id);
CREATE INDEX idx_dispatch_offers_rider_id ON dispatch_offers(rider_id);
CREATE INDEX idx_dispatch_offers_status ON dispatch_offers(status);
CREATE INDEX idx_dispatch_offers_expires_at ON dispatch_offers(expires_at);

-- ============================================================
-- payment_events: payment webhook events (idempotent processing)
-- ============================================================
CREATE TABLE payment_events (
    id              UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    event_id        VARCHAR(255) NOT NULL UNIQUE,
    event_type      VARCHAR(50) NOT NULL,
    order_id        UUID NOT NULL REFERENCES orders(id) ON DELETE RESTRICT,
    amount          NUMERIC(19,2) NOT NULL CHECK (amount >= 0),
    payload         JSONB NOT NULL,
    processed_at    TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_payment_events_order_id ON payment_events(order_id);
CREATE INDEX idx_payment_events_event_type ON payment_events(event_type);

-- ============================================================
-- order_status_history: audit trail of order status changes
-- ============================================================
CREATE TABLE order_status_history (
    id              UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    order_id        UUID NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    from_status     VARCHAR(20),
    to_status       VARCHAR(20) NOT NULL
                        CHECK (to_status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
    changed_by      UUID REFERENCES users(id) ON DELETE SET NULL,
    reason          VARCHAR(500),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_order_status_history_order_id ON order_status_history(order_id);
CREATE INDEX idx_order_status_history_created_at ON order_status_history(created_at);

-- ============================================================
-- Updated_at trigger function (optional, for automatic updated_at)
-- ============================================================
CREATE OR REPLACE FUNCTION update_updated_at_column()
RETURNS TRIGGER AS $$
BEGIN
    NEW.updated_at = NOW();
    RETURN NEW;
END;
$$ language 'plpgsql';

-- Apply updated_at triggers
CREATE TRIGGER update_users_updated_at BEFORE UPDATE ON users FOR EACH ROW EXECUTE FUNCTION update_updated_at_column();
CREATE TRIGGER update_restaurants_updated_at BEFORE UPDATE ON restaurants FOR EACH ROW EXECUTE FUNCTION update_updated_at_column();
CREATE TRIGGER update_riders_updated_at BEFORE UPDATE ON riders FOR EACH ROW EXECUTE FUNCTION update_updated_at_column();
CREATE TRIGGER update_orders_updated_at BEFORE UPDATE ON orders FOR EACH ROW EXECUTE FUNCTION update_updated_at_column();
CREATE TRIGGER update_dispatch_offers_updated_at BEFORE UPDATE ON dispatch_offers FOR EACH ROW EXECUTE FUNCTION update_updated_at_column();