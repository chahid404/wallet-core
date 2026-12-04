create table payout (
  id uuid primary key,
  wallet_id uuid not null references wallet (id),
  amount bigint not null check (amount > 0),
  currency char(3) not null,
  destination text not null check (char_length(destination) between 1 and 64),
  status text not null check (status in ('REQUESTED', 'PROCESSING', 'SETTLED', 'FAILED', 'REVERSED')),
  attempts int not null check (attempts >= 0),
  next_action_at timestamptz,
  failure_reason text check (failure_reason in ('REJECTED_BY_BANK', 'ATTEMPTS_EXHAUSTED')),
  created_at timestamptz not null,
  updated_at timestamptz not null,
  check ((failure_reason is not null) = (status = 'FAILED')),
  check ((next_action_at is not null) = (status in ('REQUESTED', 'PROCESSING')))
);

create index payout_due on payout (status, next_action_at) where next_action_at is not null;
