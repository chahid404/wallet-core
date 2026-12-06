# wallet-core

The core of an embedded-finance wallet platform: a double-entry ledger, wallets,
transfers, idempotent APIs, card-style holds, payouts to a mock bank and a
transactional outbox.

The focus is correctness under concurrency and failure. Each money rule has a
named test that runs against a real PostgreSQL. The event tests also use a real
Kafka broker. The database adds a backstop for the core rules: a non-negative
balance check, append-only triggers and a zero-sum check at commit.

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
| `GET /v1/wallets/{id}/statement` | Entries of the AVAILABLE account, newest first, keyset pagination |
| `POST /v1/wallets/{id}/holds` | Authorize a card-style hold |
| `GET /v1/holds/{id}` | Hold with status and amounts |
| `POST /v1/holds/{id}/capture` | Capture part or all of a hold, release the rest |
| `POST /v1/holds/{id}/release` | Release a hold |
| `POST /v1/payouts` | Take money out of a wallet and queue it for the bank |
| `GET /v1/payouts/{id}` | Payout with status, attempts and failure reason |
| `POST /v1/payouts/{id}/reversal` | Return a settled payout to the wallet |

Errors from the application are `application/problem+json` (RFC 9457, formerly
7807). Each business error has its own `type`; all 400 errors share
`invalid-request`. Every POST requires an `Idempotency-Key` header. Amounts are whole numbers in
minor units (SAR halalas). There is no `float` or `double` near money.

## How the parts fit

```mermaid
flowchart TB
    client([Client])

    subgraph app["wallet-core: one Spring Boot application"]
        api["api<br/>HTTP adapter<br/>Problem JSON"]
        idempotency["idempotency<br/>Replay by key"]
        wallet["wallet<br/>Transfers<br/>and holds"]
        payout["payout<br/>Worker, retries<br/>Reconciliation"]
        ledger["ledger<br/>Double-entry<br/>Locked rows"]
        outbox["outbox<br/>Events commit<br/>with the money"]
        reporting["reporting<br/>Idempotent<br/>consumer"]
    end

    bank([Mock bank])
    kafka{{Kafka}}
    db[(PostgreSQL)]

    client -->|HTTP| api
    api --> idempotency
    api --> wallet
    api --> payout
    api -.->|money types| ledger
    payout --> wallet
    wallet --> ledger
    payout --> ledger
    ledger --> outbox
    payout --> outbox
    payout -->|submit, status| bank
    outbox -->|relay, at least once| kafka
    kafka --> reporting
    app -->|every module| db
```

One deployable, one database. Each business module has `domain`,
`application` and `infrastructure` layers. `api` is the HTTP adapter and is
grouped by endpoint instead. `ModuleBoundariesTest` fails the build when a
module uses another module outside the arrows above. SQL is plain
SQL through Spring `JdbcClient`, so every lock and insert is visible in the
code.

A money request runs in one database transaction: the idempotency record, the
business rows, the ledger entries, the balance rows and the outbox event commit
together or not at all. Locks are taken in one order: idempotency key, then an
existing hold or payout row, then balance rows in account-id order. A new hold
or payout row is inserted after the balances, where no other transaction can
see it yet.

The payout worker is the exception, on purpose. It claims a payout in one
transaction, calls the bank with no transaction open, and records the answer in
a second one. The relay does the opposite, also on purpose: it keeps its
transaction open while it sends to Kafka, because sending an event twice is
harmless and paying twice is not.

## Run it

Requirements: Docker.

```bash
docker compose up --build
```

This starts PostgreSQL, Kafka and the application on `http://localhost:8080`.
Set `APP_PORT`, `POSTGRES_PORT` or `KAFKA_PORT` when a port is already in use.

Run all tests (needs Java 21 and Docker; Testcontainers starts PostgreSQL and
Kafka):

```bash
./mvnw verify
```

## Invariants and the tests that prove them

| Invariant | Test |
|---|---|
| Every ledger transaction sums to zero | `LedgerSchemaTest.rejectsTransactionThatDoesNotSumToZero`; `LedgerInvariantsPropertyTest` |
| Entries are append-only, and a committed transaction is sealed | `LedgerSchemaTest` (update, delete, truncate and a late entry are rejected) |
| A stored balance equals the sum of its entries | `LedgerInvariantsPropertyTest`, `PayoutInvariantsPropertyTest` (random operation sequences) |
| Parallel debits never overdraw | `ParallelDebitsApiTest`: 200 parallel debits over HTTP on a wallet funded for 120. Exactly 120 succeed, 80 are refused, the balance is 0 |
| Transfers in opposite directions never deadlock | `OppositeTransfersTest`; `LedgerRepositoryTest` (locks are taken in account-id order) |
| The same key and body replays the first response and books once | `IdempotencyApiTest.replayReturnsTheSameStatusAndBodyAndBooksOnce`, `twentyParallelDuplicatesBookOneTransaction` |
| The same key with another body is rejected with 422 | `IdempotencyApiTest.sameKeyWithAnotherBodyIsRejected` |
| Held money cannot be spent, and returns on release or expiry | `HoldsTest`, `HoldExpiryTest`; `WalletInvariantsPropertyTest` (random sequences with holds) |
| The hold expiry job and payout refunds do not deadlock with transfers | `HoldExpiryTest.expiryRunsAgainstParallelTransfersWithoutDeadlock`, `PayoutProcessorTest.refundsRunAgainstParallelTransfersWithoutDeadlock` |
| A payout that timed out is never refunded or retried blindly | `PayoutProcessorTest.aTimeoutLeavesThePayoutProcessingWithoutRefundOrRetry`; `PayoutReconciliationTest` (after a timeout the bank says settled or rejected; a claimed payout the bank never received is retried) |
| A late rejection from an old attempt cannot change a payout | `PayoutReconciliationTest.aLateRejectionFromAttemptOneCannotUndoASettledPayout`, `aLateRejectionFromAttemptOneCannotTouchAttemptTwoInFlight`, `aLateRejectionCannotUndoWhatReconciliationSettled` |
| A late "paid" answer settles a payout that is still open, once | `PayoutReconciliationTest.aLatePaidAnswerSettlesAPayoutWaitingForItsNextAttempt`, `...WhoseNextAttemptIsInFlight` |
| Random payout histories keep the books balanced | `PayoutInvariantsPropertyTest` |
| An event exists exactly when its business transaction committed | `OutboxTest`, `LedgerEventsTest`, `PayoutEventsTest`, `PayoutTransitionsTest` |
| A failed send leaves its batch unpublished, and the next run sends it | `OutboxRelayTest.oneFailedSendLeavesTheWholeBatchUnpublished`; `KafkaEventSenderTest` (one refused ack among three fails the batch) |
| Events of one key are sent in id order | `OutboxRelayTest.eventsOfOneKeyArriveInIdOrderWhateverOrderTheRowsWereStored` |
| Events are delivered at least once and applied once | `OutboxToReportingTest.aRelayCrashAfterTheSendResendsAndTheConsumerCountsOnce`: two records in Kafka, the amount counted once |
| Modules and layers respect the dependency rules | `ModuleBoundariesTest` |

The database is the last line of defence. `check (balance >= 0)` stops an
overdraft even if the application check is wrong, and triggers reject any
change to a ledger entry.

## Limits

Payouts
- The bank is a mock in memory. It answers at once, so there is no bank timeout
  setting, and nothing checks that the reconciliation threshold is longer than
  a bank call. A real bank client must add both.
- The mock forgets every payment on restart and never answers "pending". After
  a restart, reconciliation of an open payout gets "not found" and can submit
  it again.
- If the bank pays after a payout was failed and refunded, the books stay
  consistent with the refund and the application logs an ERROR for a manual
  correction. No ledger transaction carries the payout id.
- A payout the bank keeps reporting as pending stays in PROCESSING. There is no
  metric for stuck payouts.
- Destinations are 1 to 64 printable ASCII characters, not only spaces.
  Reversal is for the full amount only.

Holds
- A hold is captured once. Several partial captures on one hold are not
  supported.
- One hold whose expiry keeps failing makes later holds wait. There is no
  quarantine.

Outbox and events
- Delivery is at least once. Consumers must deduplicate.
- Order per payout holds with one relay and no failed send. Two relays during a
  deploy, or a failed producer batch, can deliver a newer event first.
- Published outbox rows are never deleted. There is no dead-letter topic: an
  event Kafka always refuses blocks the relay, and a consumer event that keeps
  failing blocks its partition. An unreadable record is skipped and is then
  only in the log.
- Every event costs one more insert while the balance rows are locked. This
  cost is not measured.
- During a Kafka outage the relay holds one of the 10 pool connections and an
  open transaction most of the time.
- Kafka keeps events 7 days by default. A consumer that is off longer misses
  them; the way back is a replay from the outbox table.
- Topics have one replica, because compose runs one broker.

Operations
- The jobs claim work with `FOR UPDATE SKIP LOCKED`, and tests run several
  workers, reconcilers and relays in parallel in one process. Several
  application instances are not tested. They would also not work with the
  in-memory mock bank, because each instance has its own.
- Idempotency keys never expire, and they are global, not per client, because
  there is no authentication.
- Metrics are readable at `/actuator/metrics/{name}` (`ledger.post`,
  `idempotency.replays`, `holds.expired`, `payout.transitions`,
  `outbox.unpublished`). There is no Prometheus endpoint and no dashboard, and
  the endpoint is open, because there is no authentication.
- The compose file is for a developer machine: default passwords, no TLS.

## Left out on purpose

Authentication, multi-tenancy, rate limiting, currencies other than SAR, FX,
partial payout reversal, a real bank integration, an OpenAPI document, admin
tooling and a UI.
