create table account (
  id uuid primary key,
  currency char(3) not null,
  system_code text,
  unique (id, currency),
  unique (system_code, currency)
);

create table account_balance (
  account_id uuid primary key references account (id),
  balance bigint not null check (balance >= 0)
);

create table ledger_transaction (
  id uuid primary key,
  type text not null,
  created_at timestamptz not null default now()
);

create table ledger_entry (
  id bigserial primary key,
  transaction_id uuid not null references ledger_transaction (id),
  account_id uuid not null,
  currency char(3) not null,
  amount bigint not null check (amount <> 0),
  foreign key (account_id, currency) references account (id, currency)
);

create index ledger_entry_account_idx on ledger_entry (account_id, id);
create index ledger_entry_transaction_idx on ledger_entry (transaction_id);

create function reject_mutation() returns trigger language plpgsql as $$
begin
  raise exception '% is append-only', tg_table_name using errcode = 'restrict_violation';
end $$;

create trigger ledger_entry_append_only before update or delete on ledger_entry
  for each row execute function reject_mutation();
create trigger ledger_entry_no_truncate before truncate on ledger_entry
  for each statement execute function reject_mutation();
create trigger ledger_transaction_append_only before update or delete on ledger_transaction
  for each row execute function reject_mutation();
create trigger ledger_transaction_no_truncate before truncate on ledger_transaction
  for each statement execute function reject_mutation();

create function assert_transaction_balanced() returns trigger language plpgsql
  set search_path = public, pg_temp as $$
declare
  tx uuid;
  total numeric;
  entries int;
  currencies int;
begin
  if tg_table_name = 'ledger_entry' then
    tx := new.transaction_id;
    if not exists (select 1 from ledger_transaction where id = tx and xmin = pg_current_xact_id()::xid) then
      raise exception 'ledger transaction % is sealed', tx using errcode = 'restrict_violation';
    end if;
  else
    tx := new.id;
  end if;
  select coalesce(sum(amount), 0), count(*), count(distinct currency)
    into total, entries, currencies
    from ledger_entry where transaction_id = tx;
  if entries < 2 or currencies <> 1 or total <> 0 then
    raise exception 'ledger transaction % does not sum to zero in one currency', tx
      using errcode = 'check_violation';
  end if;
  return null;
end $$;

create constraint trigger ledger_entry_balanced after insert on ledger_entry
  deferrable initially deferred for each row execute function assert_transaction_balanced();
create constraint trigger ledger_transaction_balanced after insert on ledger_transaction
  deferrable initially deferred for each row execute function assert_transaction_balanced();

insert into account (id, currency, system_code)
select gen_random_uuid(), 'SAR', code
from unnest(array['FUNDING', 'CARD_SETTLEMENT', 'PAYOUT_CLEARING', 'BANK']) as code;
