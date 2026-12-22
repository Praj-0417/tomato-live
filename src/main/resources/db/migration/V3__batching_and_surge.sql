-- Bonus: batching and surge-aware assignment. An offer remembers why it was made.
ALTER TABLE offers
    ADD COLUMN kind TEXT NOT NULL DEFAULT 'SOLO' CHECK (kind IN ('SOLO', 'BATCH')),
    ADD COLUMN batched_with UUID REFERENCES orders (id),
    ADD COLUMN surge TEXT;

-- Demand side of the surge signal: READY orders still waiting for a rider.
CREATE INDEX orders_ready_unassigned_idx ON orders (restaurant_id) WHERE status = 'READY' AND rider_id IS NULL;
