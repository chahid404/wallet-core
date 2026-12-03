create table idempotency_key (
    key             text        primary key check (char_length(key) between 1 and 255),
    request_hash    bytea       not null check (octet_length(request_hash) = 32),
    response_status int,
    response_body   text,
    created_at      timestamptz not null default now(),
    check ((response_status is null) = (response_body is null))
);
