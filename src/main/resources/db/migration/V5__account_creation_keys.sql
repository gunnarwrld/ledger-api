create table account_creation_keys (
    idempotency_key varchar(128) primary key,
    request_hash varchar(64) not null,
    account_id uuid not null unique,
    created_at timestamptz not null,
    constraint account_creation_keys_account_fk
        foreign key (account_id) references accounts(id) deferrable initially deferred
);
