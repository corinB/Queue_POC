CREATE TABLE screening (
    screening_id text PRIMARY KEY,
    opens_at timestamptz NOT NULL,
    closes_at timestamptz NOT NULL,
    starts_at timestamptz NOT NULL,
    total_quantity integer NOT NULL CHECK (total_quantity > 0),
    registered_at timestamptz NOT NULL,
    checkout_capacity integer NOT NULL CHECK (checkout_capacity > 0),
    waiting_limit integer NOT NULL CHECK (waiting_limit > 0),
    opened boolean NOT NULL DEFAULT false,
    CHECK (opens_at < closes_at AND closes_at < starts_at)
);

CREATE TABLE screening_stock (
    screening_id text PRIMARY KEY REFERENCES screening(screening_id),
    total_quantity integer NOT NULL CHECK (total_quantity > 0),
    sold_quantity integer NOT NULL CHECK (sold_quantity BETWEEN 0 AND total_quantity),
    version bigint NOT NULL DEFAULT 0
);

CREATE TABLE screening_inbox (
    event_id text PRIMARY KEY,
    screening_id text NOT NULL,
    payload text NOT NULL,
    state text NOT NULL CHECK (state IN ('PENDING', 'COMPLETE', 'CONFLICT'))
);

CREATE TABLE screening_inbox_conflict (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id text NOT NULL,
    screening_id text NOT NULL,
    payload text NOT NULL,
    UNIQUE (event_id, screening_id, payload)
);
