-- Tomato Live schema. Safety rules (one rider per order, capacity, one live offer
-- per order) are enforced here, not in application memory.

CREATE TABLE users (
    id            UUID PRIMARY KEY,
    role          TEXT        NOT NULL CHECK (role IN ('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN')),
    name          TEXT        NOT NULL,
    email         TEXT UNIQUE,
    password_hash TEXT,
    -- default drop-off point for customers, created by the eval hook or at signup
    home_lat      DOUBLE PRECISION,
    home_lng      DOUBLE PRECISION,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE restaurants (
    id         UUID PRIMARY KEY REFERENCES users (id),
    name       TEXT             NOT NULL,
    lat        DOUBLE PRECISION NOT NULL CHECK (lat BETWEEN -90 AND 90),
    lng        DOUBLE PRECISION NOT NULL CHECK (lng BETWEEN -180 AND 180),
    created_at TIMESTAMPTZ      NOT NULL DEFAULT now()
);

CREATE TABLE riders (
    id            UUID PRIMARY KEY REFERENCES users (id),
    capacity      INT         NOT NULL CHECK (capacity BETWEEN 1 AND 10),
    active_orders INT         NOT NULL DEFAULT 0,
    status        TEXT        NOT NULL DEFAULT 'OFFLINE' CHECK (status IN ('ONLINE', 'OFFLINE')),
    status_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- last line of defence: the accept UPDATE guards this too, but the DB refuses
    -- any write that would breach capacity, whatever code path issues it
    CONSTRAINT riders_capacity_not_exceeded CHECK (active_orders >= 0 AND active_orders <= capacity)
);

CREATE TABLE orders (
    id             UUID PRIMARY KEY,
    customer_id    UUID             NOT NULL REFERENCES users (id),
    restaurant_id  UUID             NOT NULL REFERENCES restaurants (id),
    rider_id       UUID REFERENCES riders (id),
    status         TEXT             NOT NULL CHECK (status IN
                       ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
    payment_status TEXT             NOT NULL DEFAULT 'PENDING' CHECK (payment_status IN ('PENDING', 'PAID')),
    total          NUMERIC(12, 2)   NOT NULL CHECK (total > 0),
    items          JSONB            NOT NULL DEFAULT '[]'::jsonb,
    drop_lat       DOUBLE PRECISION NOT NULL,
    drop_lng       DOUBLE PRECISION NOT NULL,
    created_at     TIMESTAMPTZ      NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ      NOT NULL DEFAULT now(),
    ready_at       TIMESTAMPTZ,
    assigned_at    TIMESTAMPTZ,
    picked_up_at   TIMESTAMPTZ,
    delivered_at   TIMESTAMPTZ,
    cancelled_at   TIMESTAMPTZ
);
CREATE INDEX orders_customer_idx ON orders (customer_id, created_at DESC);
CREATE INDEX orders_restaurant_idx ON orders (restaurant_id, created_at DESC);
CREATE INDEX orders_rider_active_idx ON orders (rider_id) WHERE status IN ('READY', 'PICKED_UP');

-- Append-only timeline: feeds tracking, AI support tools and the delay classifier.
CREATE TABLE order_events (
    id         BIGSERIAL PRIMARY KEY,
    order_id   UUID        NOT NULL REFERENCES orders (id),
    type       TEXT        NOT NULL,
    from_status TEXT,
    to_status  TEXT,
    actor_id   UUID,
    actor_role TEXT,
    data       JSONB       NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX order_events_order_idx ON order_events (order_id, id);

-- Idempotency-Key store. Primary key makes concurrent first-requests race-safe:
-- the loser blocks on the winner's uncommitted row, then reads its stored response.
CREATE TABLE idempotency_keys (
    user_id         UUID        NOT NULL REFERENCES users (id),
    idem_key        TEXT        NOT NULL,
    request_hash    TEXT        NOT NULL,
    response_status INT,
    response_body   JSONB,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, idem_key)
);

-- Payment webhook events. Primary key on the provider event id = replay dedupe.
CREATE TABLE payment_events (
    event_id    TEXT PRIMARY KEY,
    order_id    UUID           NOT NULL REFERENCES orders (id),
    type        TEXT           NOT NULL,
    amount      NUMERIC(12, 2) NOT NULL,
    received_at TIMESTAMPTZ    NOT NULL DEFAULT now()
);

-- Dispatch queue (producer: READY transition; consumer: DispatchWorker).
CREATE TABLE dispatch_jobs (
    id           BIGSERIAL PRIMARY KEY,
    order_id     UUID        NOT NULL REFERENCES orders (id),
    status       TEXT        NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'RUNNING', 'DONE', 'CANCELLED')),
    run_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    locked_until TIMESTAMPTZ,
    attempts     INT         NOT NULL DEFAULT 0,
    last_error   TEXT,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);
-- at most one open job per order, even if READY were somehow written twice
CREATE UNIQUE INDEX dispatch_jobs_one_open_per_order ON dispatch_jobs (order_id) WHERE status IN ('PENDING', 'RUNNING');
CREATE INDEX dispatch_jobs_due_idx ON dispatch_jobs (run_at) WHERE status IN ('PENDING', 'RUNNING');

CREATE TABLE offers (
    id          UUID PRIMARY KEY,
    order_id    UUID        NOT NULL REFERENCES orders (id),
    rider_id    UUID        NOT NULL REFERENCES riders (id),
    status      TEXT        NOT NULL CHECK (status IN ('PENDING', 'ACCEPTED', 'EXPIRED', 'REJECTED', 'CANCELLED')),
    distance_m  DOUBLE PRECISION,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at  TIMESTAMPTZ NOT NULL,
    responded_at TIMESTAMPTZ
);
-- never two riders for one order
CREATE UNIQUE INDEX offers_one_accepted_per_order ON offers (order_id) WHERE status = 'ACCEPTED';
-- offers go out one rider at a time per order
CREATE UNIQUE INDEX offers_one_pending_per_order ON offers (order_id) WHERE status = 'PENDING';
CREATE INDEX offers_rider_pending_idx ON offers (rider_id) WHERE status = 'PENDING';
CREATE INDEX offers_order_idx ON offers (order_id);
CREATE INDEX offers_pending_expiry_idx ON offers (expires_at) WHERE status = 'PENDING';
