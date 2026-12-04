create table outbox_event (
  id bigserial primary key,
  event_id uuid not null unique,
  topic text not null,
  aggregate_id text not null,
  payload jsonb not null,
  correlation_id text,
  created_at timestamptz not null default now(),
  published_at timestamptz
);

create index outbox_event_unpublished on outbox_event (id) where published_at is null;
