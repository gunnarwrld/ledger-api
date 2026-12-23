create table holds (
    id uuid primary key,
    account_id uuid not null references accounts(id) on delete restrict,
    amount_minor bigint not null check (amount_minor > 0),
    captured_minor bigint not null default 0,
    currency_code varchar(3) not null check (currency_code ~ '^[A-Z]{3}$'),
    status varchar(12) not null check (status in ('ACTIVE', 'EXHAUSTED', 'RELEASED', 'EXPIRED')),
    expires_at timestamptz not null,
    created_at timestamptz not null,
    resolved_at timestamptz,
    idempotency_key varchar(128) not null unique,
    request_hash varchar(64) not null,
    version bigint not null default 0,
    constraint holds_captured_bounds check (captured_minor >= 0 and captured_minor <= amount_minor)
);

create index idx_holds_active on holds(account_id) where status = 'ACTIVE';
create index idx_holds_due on holds(expires_at) where status = 'ACTIVE';

create function assert_active_holds_within_balance() returns trigger language plpgsql as $$
declare
    target_account uuid;
    held bigint;
    posted bigint;
begin
    if tg_table_name = 'accounts' then
        target_account := new.id;
    else
        -- A hold update that does not raise the account's active held amount (expiry, release,
        -- capture) cannot break the invariant. Skipping it keeps the sweeper, which holds hold
        -- rows across accounts, from taking account locks at commit.
        if tg_op = 'UPDATE'
           and old.account_id = new.account_id
           and (new.status <> 'ACTIVE'
                or (old.status = 'ACTIVE'
                    and new.amount_minor - new.captured_minor <= old.amount_minor - old.captured_minor)) then
            return null;
        end if;
        target_account := new.account_id;
    end if;

    if tg_table_name = 'accounts' then
        -- The update that fired this trigger already locked and wrote the account row.
        select a.balance_minor
          into posted
          from accounts a
         where a.id = target_account;
    else
        -- Write the account row (no value changes) before summing, so two transactions that add
        -- holds or lower the balance of one account check one after the other. Under READ
        -- COMMITTED the second waits and its sum then sees the first's committed holds. Under
        -- REPEATABLE READ or SERIALIZABLE its snapshot cannot see them, but the row written by a
        -- concurrent transaction makes it fail with a serialization error instead.
        update accounts a
           set balance_minor = a.balance_minor
         where a.id = target_account
        returning a.balance_minor into posted;
    end if;

    select coalesce(sum(h.amount_minor - h.captured_minor), 0)::bigint
      into held
      from holds h
     where h.account_id = target_account
       and h.status = 'ACTIVE';

    if held > posted then
        raise exception 'account % active holds % exceed posted balance %', target_account, held, posted;
    end if;
    return null;
end;
$$;

create constraint trigger holds_within_balance
    after insert or update on holds
    deferrable initially deferred
    for each row execute function assert_active_holds_within_balance();

create constraint trigger account_holds_within_balance
    after update on accounts
    deferrable initially deferred
    for each row execute function assert_active_holds_within_balance();
