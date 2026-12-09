CREATE TABLE reservation_state (
    reservation_id text PRIMARY KEY,
    entry_id text NOT NULL UNIQUE,
    order_id text NOT NULL UNIQUE,
    screening_id text NOT NULL,
    buyer_id text NOT NULL,
    deadline timestamptz NOT NULL,
    version bigint NOT NULL DEFAULT 0,
    state text NOT NULL,
    work text NOT NULL,
    pending boolean NOT NULL,
    actionable boolean NOT NULL DEFAULT false,
    CHECK (length(buyer_id) > 0)
);

CREATE INDEX reservation_pending_idx ON reservation_state (deadline, reservation_id) WHERE pending;
CREATE INDEX reservation_screening_idx ON reservation_state (screening_id);
