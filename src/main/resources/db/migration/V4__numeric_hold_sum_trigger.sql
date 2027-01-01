create or replace function assert_active_holds_within_balance() returns trigger language plpgsql as $$
declare
    target_account uuid;
    held numeric;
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

    select coalesce(sum(h.amount_minor - h.captured_minor), 0)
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
