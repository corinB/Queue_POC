CREATE TABLE admission_preparation (
    entry_id text PRIMARY KEY,
    screening_id text NOT NULL REFERENCES screening (screening_id),
    buyer_id text NOT NULL,
    status text NOT NULL CHECK (status IN ('PREPARED', 'ADMITTED', 'CLOSED')),
    observed_at timestamptz NOT NULL,
    reservation_id text UNIQUE REFERENCES reservation_state (reservation_id),
    admitted_at text,
    purchase_deadline text,
    CHECK (length(entry_id) > 0 AND length(buyer_id) > 0),
    CHECK (
        (status = 'ADMITTED' AND reservation_id IS NOT NULL AND admitted_at IS NOT NULL AND purchase_deadline IS NOT NULL)
        OR
        (status <> 'ADMITTED' AND reservation_id IS NULL AND admitted_at IS NULL AND purchase_deadline IS NULL)
    )
);
