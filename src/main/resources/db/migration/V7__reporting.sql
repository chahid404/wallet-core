create table processed_event (
  event_id uuid primary key,
  processed_at timestamptz not null default now()
);

create table daily_volume (
  day date not null,
  currency char(3) not null,
  total bigint not null check (total >= 0),
  primary key (day, currency)
);
