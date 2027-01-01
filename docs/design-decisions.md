# Design decisions

This page explains why Ledger Forge stores, checks and locks money the way it does. The [README](../README.md) has the short version.

## Double entry

Every movement is a journal entry with at least two postings. Before insert, `JournalEntryRules` checks that the entry uses one currency, has only positive minor-unit amounts, and has equal debit and credit totals. Two deferred PostgreSQL constraint triggers (`journal_entry_must_balance`, `posting_must_balance_entry`) check the finished entry again at commit. They also check that each posting's currency matches its account's currency, so a partial or mixed insert cannot land.

An opening balance debits the per-currency cash control account (`CASH_ASSET`, system key `CASH:<currency>`) and credits the customer wallet. A transfer debits the source wallet and credits the destination wallet. Transfers are allowed only between two customer wallets of the transfer's currency.

No floating-point amount enters the API or the ledger. `1250` `SEK` means 12.50 SEK. Balances are `bigint` and must stay non-negative. Additions and subtractions use exact arithmetic, so an overflow becomes `422` instead of wrapping.

## Balance projection

`accounts.balance_minor` is a read projection kept in the same transaction as the postings. It is not the audit trail. Two more deferred triggers (`account_balance_matches_postings`, `posting_balance_matches_account`) reject a commit when the projection disagrees with the signed sum of the account's postings: credits increase a wallet, and debits increase cash. Statements are read from the postings.

## Idempotency

`POST /api/v1/accounts` accepts an optional `Idempotency-Key` of 1 to 128 characters. Without the header it creates a new wallet on every call. With the key, the service hashes the trimmed name, the currency and the opening balance. The name is length-prefixed so a name that contains `|` cannot imitate another field. The key, hash, account id and created time live in `account_creation_keys`, not in `idempotency_records`. The key row is inserted and flushed before the account row; the foreign key to `accounts` is deferrable, as in the transfer receipt. A replay returns `201` and the same `Location`. The body is the account as it is now, with posted, held and available amounts from the same read as `GET /api/v1/accounts/{id}`, so a later transfer or hold is visible. The same key with a different hash returns `409`. A refused request rolls the key row back.

`POST /api/v1/transfers` requires an `Idempotency-Key` of 1 to 128 characters. The service hashes the canonical request (`source|destination|amount|currency`) with SHA-256. It writes the key, the hash, the transfer id and the journal entry id in the same transaction as the balance update and the postings.

The idempotency row is inserted and flushed before the wallets are locked. A second request with the same key blocks on the primary key until the first transaction commits or rolls back:

- Same key and same hash returns the original receipt (`201`) and does not post again.
- Same key and a different hash returns `409 Conflict`.
- A rejected transfer (validation, unknown account, insufficient funds) rolls the idempotency row back, so the key can be reused after the caller fixes the request.
- Only a duplicate idempotency-key violation is treated as a replay. Other integrity failures, including the balance trigger, are never turned into a successful retry. Constraint violations are reported as `409`.

## Locking

Transfers run at PostgreSQL `READ COMMITTED`. Before checking funds or changing a balance, `AccountLocks` loads each involved account, then refreshes it with `PESSIMISTIC_WRITE`, in ascending UUID string order. Opening balances lock the new wallet and the cash control account the same way.

The refresh matters. A cash control account may already be loaded by its system key, and a new wallet is already in the persistence context after insert. A plain `SELECT ... FOR UPDATE` without a refresh keeps the stale snapshot, and Hibernate then fails with a version conflict instead of waiting for the latest committed balance. Refreshing under the lock replaces that snapshot once the row lock is held.

Locking in one global order prevents deadlocks between A→B and B→A transfers, and between a transfer and an opening balance on the same wallet. `@Version` stays on `Account` as a stale-write check on `UPDATE`.

If two requests race to create the first cash control account for a currency, the unique `system_key` constraint fails the loser, and the whole account-creation transaction is retried. Transfers and account creation retry transient lock and version conflicts up to 5 attempts in total, so a contended transfer is not reported as a server error while the funds are still there.

## Holds

A hold reserves part of one wallet's posted balance for a limited time. Creating, capturing, or releasing a hold does not write a journal entry. Posted `balanceMinor` changes only when a transfer posts. Available funds are `balanceMinor` minus the remaining amount of unexpired `ACTIVE` holds, computed under the account row lock.

`POST /api/v1/holds` requires an `Idempotency-Key`. The hold row stores that key, so a retry with the same body returns the original hold and a retry with a different body returns `409`. A plain transfer must fit in available funds. A transfer that names `holdId` draws from that hold's remaining amount and may capture the same hold more than once until it is `EXHAUSTED`. Capture uses the same exactly-once transfer pipeline as any other transfer; the request hash appends `|hold:<id>` only when `holdId` is present, so existing keys keep the same hash.

Lock order is always accounts first, in UUID string order, then the hold row. Hold creation locks the wallet before it samples the clock or inserts the hold, so a wait that crosses another hold's expiry uses the later time and the new lifetime starts then. Before any funds check the service marks that account's due holds `EXPIRED`. Expiry is therefore correct even if the scheduled sweeper has not run. The sweeper only tidies remaining due rows, in batches of 200 with `FOR UPDATE SKIP LOCKED`. A deferred trigger rejects a commit when active hold remaining exceeds the posted balance.

`GET /api/v1/holds/{id}` and the list of active holds write nothing and take no wallet lock. Both compare `expiresAt` with the clock, so a hold past its deadline reads as `EXPIRED`, or is left out of the list, before the sweep has marked its row.

The sum of active holds is a `numeric` in PostgreSQL and a `BigDecimal` in Kotlin, both in the service and in the trigger that guards the balance (`V4`). Holds whose sum does not fit in 64 bits are refused as missing funds.

Account and balance reads run at `READ COMMITTED` whatever the datasource default is, and take no lock at first. Posted and held amounts come from one statement, with holds counted when they expire after the time sampled just before it. If a counted hold expires before the statement ends, money may have moved since that time, so the read is repeated. After four such reads the last one takes a share lock on the wallet row first: transfers and hold changes for that wallet wait until it ends, and it reports the amounts at its own time. A read therefore never fails because holds expire during it.

Default hold lifetime is 15 minutes and the maximum is 7 days. An account may have at most 20 active holds.

## Append-only audit

`JournalEntry` and `Posting` are `@Immutable` in Hibernate. The triggers `journal_entries_append_only` and `postings_append_only` reject `UPDATE` and `DELETE` in PostgreSQL. Foreign keys use `ON DELETE RESTRICT`. The balance column can change; the posting history cannot.

## Out of scope

This is an internal ledger demonstration, not a payment rail. Authentication, multi-tenancy, FX, fees, settlement, reversals and retention policy are out of scope. Opening balances are demo funding entries against the internal cash control account.
