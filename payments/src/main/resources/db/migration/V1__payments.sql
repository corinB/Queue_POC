create table payment_order (
    order_id text primary key,
    approval_key text not null unique,
    snapshot text not null
);

create table payment_receipt (
    work_key text primary key,
    order_id text not null references payment_order(order_id),
    kind text not null check (kind in ('APPROVAL', 'REFUND')),
    payload text not null,
    ready_at timestamptz,
    lease_until timestamptz,
    lease_token text,
    check ((lease_until is null) = (lease_token is null))
);

create index payment_receipt_open_order on payment_receipt (order_id, kind) where ready_at is not null;
create index payment_receipt_ready on payment_receipt (ready_at, work_key) where ready_at is not null;
