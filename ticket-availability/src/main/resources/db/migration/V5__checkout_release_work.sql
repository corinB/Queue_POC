CREATE TABLE checkout_release_work (
    entry_id text PRIMARY KEY,
    reservation_id text NOT NULL UNIQUE REFERENCES reservation_state (reservation_id),
    screening_id text NOT NULL,
    buyer_id text NOT NULL,
    order_id text NOT NULL,
    outcome text NOT NULL CHECK (outcome IN ('SOLD', 'DECLINED', 'EXPIRED', 'ABANDONED')),
    occurred_at timestamptz NOT NULL,
    event_id text NOT NULL UNIQUE,
    registered_at timestamptz,
    CHECK (length(entry_id) > 0 AND length(screening_id) > 0 AND length(buyer_id) > 0
        AND length(order_id) > 0 AND length(event_id) > 0)
);

CREATE INDEX checkout_release_work_pending_idx
    ON checkout_release_work (occurred_at, entry_id) WHERE registered_at IS NULL;
