# wallet-core

The core of an embedded-finance wallet platform: a double-entry ledger, wallets,
transfers, idempotent APIs and card-style holds.

The focus is correctness under concurrency and failure. Every money rule is
enforced in PostgreSQL and proved by a named test against a real database.

![Java 21](https://img.shields.io/badge/Java-21-ED8B00?logo=openjdk&logoColor=white)
![Spring Boot 3.5](https://img.shields.io/badge/Spring%20Boot-3.5-6DB33F?logo=springboot&logoColor=white)
![PostgreSQL 17](https://img.shields.io/badge/PostgreSQL-17-4169E1?logo=postgresql&logoColor=white)
![Testcontainers](https://img.shields.io/badge/tests-Testcontainers%20%2B%20jqwik-291A3F)

## What it does

| Method and path | Effect |
|---|---|
| `POST /v1/wallets` | Create a wallet with an AVAILABLE and a HELD account |
| `GET /v1/wallets/{id}` | Wallet with `available` and `held` balances |
| `POST /v1/wallets/{id}/top-ups` | Fund a wallet |
| `POST /v1/transfers` | Move money between two wallets |
| `GET /v1/wallets/{id}/statement` | Entries, newest first, keyset pagination |
| `POST /v1/wallets/{id}/holds` | Authorize a card-style hold |
| `POST /v1/holds/{id}/capture` | Capture part or all of a hold, release the rest |
| `POST /v1/holds/{id}/release` | Release a hold |

Errors are `application/problem+json` with a stable `type` per error.
Every POST requires an `Idempotency-Key` header.

## Design highlights

**Double-entry ledger enforced by the database**
- Entries are append-only. Triggers reject `UPDATE`, `DELETE` and `TRUNCATE`.
- A deferred constraint trigger checks at commit that each transaction sums to zero.
- A committed ledger transaction is sealed: no entry can be added to it later.
- `CHECK (balance >= 0)` is the overdraft backstop if application code is wrong.
- Money is `long` minor units with `Math.addExact`. No `float` or `double` near money.

**Concurrency**
- Pessimistic row locks (`SELECT ... FOR UPDATE`) on balance rows, always in account-id order.
- Global lock order: idempotency key → hold row → balance rows. This prevents deadlocks.
- Tested: 200 parallel debits over HTTP on a wallet funded for exactly 120.
  Exactly 120 succeed, 80 fail cleanly, the final balance is 0.
- Tested: opposite transfers A→B and B→A in parallel. No deadlock, total unchanged.

**Idempotency**
- The stored response is written in the same DB transaction as the business change.
  It exists if and only if the effect was committed.
- A concurrent duplicate waits on the key and then replays the first response.
- The same key with a different request body is rejected with 422.

**Holds**
- Holds are real ledger movements (AVAILABLE → HELD), so no balance changes without an entry.
- Explicit state machine: AUTHORIZED → CAPTURED / RELEASED / EXPIRED.
- An expiry job uses `FOR UPDATE SKIP LOCKED`. It is written to be safe with several instances, but only one instance is tested.

**Architecture**
- Modular monolith with Spring Modulith. Module boundaries and layers are checked by tests (ArchUnit).
- Each module has `domain` / `application` / `infrastructure` layers.
- Plain SQL through Spring `JdbcClient`, no JPA, so every lock and insert is visible in the code.
- Property-based tests with jqwik check the ledger and wallet invariants.

## Run it

Requirements: Java 21 and Docker.

```bash
docker compose up -d
./mvnw spring-boot:run
```

Run all tests (Testcontainers starts PostgreSQL):

```bash
./mvnw verify
```

## Roadmap

- [x] Ledger
- [x] Wallet API
- [x] Idempotency
- [x] Concurrency proofs
- [x] Card-style holds
- [ ] Payouts with a fenced worker and reconciliation
- [ ] Transactional outbox to Kafka

## Not in scope

Authentication, multi-tenancy, rate limiting, FX and more than one currency, and a UI.
