CREATE TABLE screening_sale (
    hold_id text PRIMARY KEY,
    screening_id text NOT NULL REFERENCES screening_stock(screening_id),
    reservation_id text NOT NULL,
    quantity integer NOT NULL CHECK (quantity > 0),
    restored boolean NOT NULL DEFAULT false
);
