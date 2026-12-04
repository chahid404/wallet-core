create table hold (
  id uuid primary key,
  wallet_id uuid not null references wallet (id),
  amount bigint not null check (amount > 0),
  captured_amount bigint not null check (captured_amount between 0 and amount),
  status text not null check (status in ('AUTHORIZED', 'CAPTURED', 'RELEASED', 'EXPIRED')),
  expires_at timestamptz not null,
  created_at timestamptz not null,
  updated_at timestamptz not null,
  check ((status = 'CAPTURED') = (captured_amount > 0)),
  check (expires_at > created_at)
);

create index hold_due_for_expiry on hold (expires_at) where status = 'AUTHORIZED';
