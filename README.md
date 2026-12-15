# LedgerPulse

A payments backend built around one idea: **money movements must be correct before they are fast.**

LedgerPulse records every transfer as balanced postings in a double-entry ledger, makes every write
safe to retry, and keeps its own books honest with a continuous reconciliation check.

**Stack:** Java 21 (virtual threads) · Spring Boot 3.4 · PostgreSQL · Flyway · Docker · Prometheus / Grafana

---

## What it does

- **Double-entry ledger.** Each transfer is a set of immutable postings that sum to zero. The service
  rejects unbalanced transfers, and a deferred Postgres trigger rejects them again at commit, so a
  bug can't corrupt the books.
- **Safe retries.** Payment and refund requests take an `Idempotency-Key`. A duplicate returns the
  original response. A concurrent duplicate gets a conflict. A unique constraint settles the race.
- **No overspending.** Balances are updated under row locks with a non-negative guard. A test fires
  100 parallel debits at one account to prove it.
- **Hold, then settle.** A payment first reserves funds, then calls the payment provider, then
  settles or reverses. The provider call happens outside any database transaction, so slow network
  calls never hold locks.
- **Async confirmation.** The provider can answer `PENDING` and confirm later through an HMAC-signed
  webhook. Replayed events are ignored.
- **Reliable events.** Events are written to an outbox table in the same transaction as the state
  change, then published by a relay. No event is lost if the process crashes between the two steps.
- **Refunds.** Full or partial, idempotent, and capped at the amount originally paid.
- **Reconciliation.** A scheduled job checks that total debits equal total credits and that each
  stored balance equals the sum of its postings. It also expires holds that were never settled.

## How a payment flows

Each numbered step below is its own short database transaction. The provider call sits between
two committed steps, so no lock is held while waiting on the network.

```mermaid
sequenceDiagram
  autonumber
  participant C as Client
  participant S as Payment service
  participant DB as PostgreSQL
  participant P as Payment provider

  C->>S: POST /v1/payments (Idempotency-Key)
  S->>DB: Claim the key (replay or conflict if seen)
  S->>DB: Hold: debit payer, credit PSP_SUSPENSE
  S->>P: authorize (no DB lock held)
  alt Captured
    S->>DB: Settle: debit PSP_SUSPENSE, credit payee, write outbox event
  else Declined
    S->>DB: Reverse: return the hold to the payer, write outbox event
  else Pending
    S->>DB: Mark AUTHORIZED, keep the hold
    P-->>S: Signed webhook (capture or fail) later
    S->>DB: Settle or reverse, once per provider event
  end
  S->>DB: Mark the key completed
  S-->>C: 201 with the payment
```

Payment status moves through a small state machine:

```mermaid
stateDiagram-v2
  [*] --> PROCESSING: funds held
  PROCESSING --> SUCCEEDED: captured
  PROCESSING --> FAILED: declined
  PROCESSING --> AUTHORIZED: provider pending
  AUTHORIZED --> SUCCEEDED: capture webhook
  AUTHORIZED --> FAILED: fail webhook or hold expired
  SUCCEEDED --> PARTIALLY_REFUNDED: partial refund
  SUCCEEDED --> REFUNDED: full refund
  PARTIALLY_REFUNDED --> REFUNDED: remaining refunded
```

Money moves between typed accounts: `USER_WALLET`, `MERCHANT_PAYABLE`, `PSP_SUSPENSE` and
`FEE_INCOME`. In the background, an outbox relay publishes the stored events, and a reconciliation
job audits the ledger once a minute.

## Run it

You need Docker. You don't need a JDK, because the image builds the app itself.

```bash
docker compose up --build
curl localhost:8080/actuator/health
```

| URL | Purpose |
|-----|---------|
| `localhost:8080` | API |
| `localhost:8080/actuator/prometheus` | Metrics |
| `localhost:9090` | Prometheus |
| `localhost:3000` | Grafana (Prometheus already connected) |

Stop and wipe data with `docker compose down -v`.

## API

| Method | Path | Notes |
|--------|------|-------|
| `POST` | `/v1/payments` | Requires `Idempotency-Key`. Returns `201`, `409` or `422`. |
| `GET` | `/v1/payments/{id}` | |
| `POST` | `/v1/payments/{id}/refunds` | Requires `Idempotency-Key`. |
| `POST` | `/v1/webhooks/psp` | Requires `X-PSP-Signature` (HMAC-SHA256). Returns `200` or `401`. |
| `GET` | `/v1/accounts/{id}/balance` | |
| `GET` | `/v1/accounts/{id}/ledger` | Paged postings. |
| `GET` | `/v1/reconciliation/report` | Current integrity report. |

## Observability

Metrics go to Prometheus through Micrometer. The one to watch is the `ledger_imbalance` gauge, which
must always read `0`. Request latency histograms and `payments_created_total{outcome}` are also
exported.

## Tests

Integration tests run against a real PostgreSQL through Testcontainers, so Docker must be running.
They cover concurrency, idempotency, webhooks, refunds, the outbox and reconciliation.

```bash
gradle test    # JDK 21, Gradle 8.11
```

## Load testing

`load/payments.js` is a [k6](https://k6.io) script that ramps to 20 virtual users creating payments.
Run it against the local stack:

```bash
docker compose up --build -d
NET=$(docker network ls --format '{{.Name}}' | grep -i ledgerpulse | grep -i default | head -1)
docker run --rm --network "$NET" -v "$PWD/load":/scripts:ro \
  -e BASE_URL=http://app:8080 grafana/k6 run /scripts/payments.js
```

Each request does a full write path: idempotency claim, a multi-posting transfer under row locks and
an outbox insert, so this measures end-to-end write throughput, not reads.

**Results** (local, single instance, Docker; 50 s ramp to 20 virtual users):

| Metric | Value |
|--------|-------|
| Payments created | 3,691 |
| Failures | 0 (100% `201`) |
| Throughput | 73.8 payments/s |
| Latency median | 214 ms |
| Latency p95 / p99 | 452 ms / 614 ms |
| Max latency | 1.09 s |

Machine: Apple-Silicon Mac, Docker-in-VM on Rancher Desktop.

## Known limits

- The payment provider is a mock. There is no real card or bank integration.
- Events go to a logging publisher. Swapping in Kafka or another broker means implementing one
  interface, `EventPublisher`.
- There is no authentication on the API.
- Redis is started by Docker Compose but not used yet.
