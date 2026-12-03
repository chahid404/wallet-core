create table wallet (
  id uuid primary key,
  owner_ref text not null,
  currency char(3) not null,
  available_account_id uuid not null unique,
  held_account_id uuid not null unique,
  created_at timestamptz not null default now(),
  check (available_account_id <> held_account_id),
  foreign key (available_account_id, currency) references account (id, currency),
  foreign key (held_account_id, currency) references account (id, currency)
);
