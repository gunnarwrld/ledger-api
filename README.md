# Ledger Forge API

A Kotlin and Spring Boot REST service for a small, auditable wallet ledger. It stores money as signed 64-bit integer minor units, writes every movement as a balanced double-entry journal in PostgreSQL, and serializes concurrent wallet changes with database row locks.

**Kotlin · Spring Boot 4 · PostgreSQL 17 · Flyway · Testcontainers**

[![CI](https://github.com/gunnarwrld/ledger-api/actions/workflows/ci.yml/badge.svg)](https://github.com/gunnarwrld/ledger-api/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

> **Status:** a working internal-ledger demo that runs locally with Docker Compose. It is not a payment rail, and this repository documents no hosted instance.

## Highlights

- **Double entry, checked twice.** Each journal entry needs at least two postings in one currency with equal debit and credit totals. The application checks this before insert, and deferred PostgreSQL constraint triggers check the finished entry again at commit. Proven by `JournalEntryRulesTest` (3 cases) and `postgres rejects journal mutation and unbalanced entries`.
- **Integer minor units only.** No floating-point amount enters the API or the ledger: `1250` `SEK` means 12.50 SEK. Exact arithmetic turns a balance overflow into `422`; no test covers the overflow path.
- **Idempotent transfers.** `POST /api/v1/transfers` stores the key, request hash and receipt in the same transaction as the postings. Proven by `replaying the same idempotency key returns the original receipt and posts once`, `reusing an idempotency key for a different transfer conflicts and does not post again`, `a failed transfer does not consume the idempotency key` and `concurrent retries of one idempotency key post the transfer once` (16 parallel requests, one posting).
- **Row locks in one global order.** Every involved account is locked with `PESSIMISTIC_WRITE` in ascending UUID order and refreshed under the lock. Proven by `concurrent transfers cannot overdraw and keep the projection consistent` (24 parallel transfers, exactly 10 succeed), `opposite concurrent transfers do not lose updates or deadlock` (40 transfers) and `concurrent opening balances keep the cash control account consistent` (12 wallets).
- **Holds that reserve money.** `POST /api/v1/holds` sets part of a balance aside for a limited time. A plain transfer cannot spend it, and a transfer that names the hold can. Expiry counts even if the background sweeper has not run. Proven by `a plain transfer cannot spend held money but a matching capture can`, `hold creation racing a plain transfer never spends reserved money` and `capture racing the sweeper at expiry never double-spends`.
- **Append-only audit trail.** Database triggers reject `UPDATE` and `DELETE` on journal entries and postings, and reject a commit where a stored balance disagrees with its postings. `postgres rejects journal mutation and unbalanced entries` covers a changed posting and a changed balance; no test tries a `DELETE`.
- **RFC 9457 errors.** Errors are Problem Details responses. Proven by `account validation failures use problem details` and `transfer validation and missing accounts use problem details`.

## Architecture

```text
HTTP  /api/v1          LedgerController
                         |  problem details (RFC 9457)
AccountService           TransferService          HoldService
  opening journals         idempotency + retries    reservations + expiry
         \                 |                       /
          JournalWriter / AccountLocks
                 |
        Spring Data JPA + Hibernate
                 |
        Flyway schema  ->  PostgreSQL 17
        append-only triggers, deferred balance checks
```

The API process is stateless. PostgreSQL is the source of truth: Flyway creates the tables and triggers, Hibernate only validates the mapping, and each command commits the balance projection and its journal together. Actuator exposes a readiness probe that the Compose health check uses.

The full reasoning behind double entry, idempotency, locking, holds and the audit trail is in [docs/design-decisions.md](docs/design-decisions.md).

Checked-in contract: [`openapi.yaml`](openapi.yaml). Runtime docs: `http://localhost:8080/swagger-ui` and `http://localhost:8080/v3/api-docs`.

| Method | Path | Purpose |
| --- | --- | --- |
| `POST` | `/api/v1/accounts` | Create a wallet, optionally with an opening balance and an idempotency key (`201`) |
| `GET` | `/api/v1/accounts/{id}` | Read account metadata with posted, held and available amounts |
| `GET` | `/api/v1/accounts/{id}/balance` | Read the posted, held and available amounts and the currency |
| `GET` | `/api/v1/accounts/{id}/statement` | Read the latest 500 posting lines, oldest first |
| `GET` | `/api/v1/accounts/{id}/holds` | List a wallet's active holds, newest first |
| `POST` | `/api/v1/holds` | Reserve available funds, with an idempotency key |
| `GET` | `/api/v1/holds/{id}` | Read one hold |
| `POST` | `/api/v1/holds/{id}/release` | Release a hold; a retry returns the current hold |
| `POST` | `/api/v1/transfers` | Move money between two wallets of one currency (`201`), optionally from a hold (`holdId`) |

`POST /api/v1/transfers` and `POST /api/v1/holds` require an `Idempotency-Key` header of 1 to 128 characters. `POST /api/v1/accounts` accepts the same header as optional. The same key with the same request returns the original receipt, hold or account without posting again. An account replay shows the wallet as it is now. The same key with a different request returns `409`. A rejected request does not use up its key.

| Status | When |
| --- | --- |
| `400` | Invalid body or path, missing, blank or too long `Idempotency-Key`, same source and destination, currency mismatch |
| `404` | Unknown account or hold |
| `409` | Idempotency key reused with a different request, or another database constraint conflict |
| `422` | Insufficient available funds, balance overflow, or a hold that cannot be used (`code` is `HOLD_EXPIRED`, `HOLD_INSUFFICIENT` or `HOLD_NOT_ACTIVE`) |

[Forge Wallet](https://github.com/gunnarwrld/forge-wallet-android) is an offline-first Android client that sends transfers to this API with idempotency keys.

## Quick start

You need Docker with Compose. JDK 21 is needed only to run Gradle on the host. The first build downloads images and Gradle dependencies; after that the demo needs no outside service and has no time limit.

```bash
docker compose up --build -d --wait
```

The command returns once Flyway has applied the schema and `http://localhost:8080/actuator/health/readiness` answers. PostgreSQL is published on port `5432` with `ledger` / `ledger` credentials, for local development only. Data lives in the `ledger-postgres-data` volume; `docker compose down -v` removes it.

To run the API from Gradle against the Compose database instead:

```bash
docker compose up -d postgres
./gradlew bootRun
```

Override the database with `DB_URL`, `DB_USER` and `DB_PASSWORD`, and the port with `PORT`.

Create two wallets, then transfer between them with a stable key:

```bash
curl -sS -X POST http://localhost:8080/api/v1/accounts \
  -H 'Content-Type: application/json' \
  -d '{"name":"Everyday","currencyCode":"SEK","openingBalanceMinor":50000}'

curl -sS -X POST http://localhost:8080/api/v1/accounts \
  -H 'Content-Type: application/json' \
  -d '{"name":"Savings","currencyCode":"SEK","openingBalanceMinor":0}'

curl -i -X POST http://localhost:8080/api/v1/transfers \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: savings-transfer-001' \
  -d '{"sourceAccountId":"<everyday-id>","destinationAccountId":"<savings-id>","amountMinor":1250,"currencyCode":"SEK"}'

curl -sS http://localhost:8080/api/v1/accounts/<account-id>/balance
curl -sS http://localhost:8080/api/v1/accounts/<account-id>/statement
```

## Tests and CI

[![Coverage](.github/badges/coverage.svg)](https://github.com/gunnarwrld/ledger-api/actions/workflows/ci.yml)

CI runs 99 test cases, counting each parametrized case. Five are unit tests for the journal and hold rules and need no database. The others are integration tests that start PostgreSQL 17 with Testcontainers and run the real Flyway migrations, triggers included, so Docker must be running.

```bash
./gradlew test
./gradlew check                            # adds ktlint and detekt
./gradlew koverXmlReport koverHtmlReport   # coverage in build/reports/kover
```

[`.github/workflows/ci.yml`](.github/workflows/ci.yml) runs on pull requests and on pushes to `master`. It runs `./gradlew check` with the Kover reports, writes a test and coverage summary, fails if the committed coverage badge disagrees with the Kover line coverage, uploads the reports as an artifact and builds the container image. After a coverage change, refresh the badge with `python3 scripts/ci_summary.py --write`.

## Limits

- An internal ledger demo: no authentication, multi-tenancy, FX, fees, settlement, reversals or retention policy. Do not expose it publicly.
- Opening balances are demo funding entries against an internal cash control account per currency.
- Transfers run only between two customer wallets of the same currency.
- A hold lasts 15 minutes by default and at most 7 days, and a wallet can have at most 20 active holds.
- Statements return at most the latest 500 posting lines, with no paging.
- Contended transfers are retried up to 5 attempts on transient lock or version conflicts; after that the error reaches the caller.

## License

MIT. See [LICENSE](LICENSE).
