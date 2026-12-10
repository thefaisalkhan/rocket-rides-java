# Architecture: idempotent "create ride + charge card" API

Written like a system design answer: requirements, components, data model, request flow, failure modes, trade-offs.

## 1. Requirements

**Functional**
- `POST /rides` creates a ride and charges the rider's card.
- The client sends an `Idempotency-Key` header and may retry freely.

**Non-functional (the hard part)**
- A retry never creates a second ride and never charges twice.
- Correct when the server crashes at any point, when identical requests race, and when the payment provider is slow, down or declines.
- A receipt/notification is sent at least once, only after the ride is really committed.

**Out of scope:** real payments, auth, horizontal sharding, multi-region.

## 2. High-level architecture

```mermaid
flowchart LR
    C[Client / mobile app] -->|POST /rides + Idempotency-Key| API

    subgraph App["Spring Boot app (stateless, N replicas)"]
        API[RideController<br/>HTTP, status mapping]
        SVC[RideService<br/>recovery-point state machine]
        ENQ[StagedJobEnqueuer<br/>polls every 1s]
        REAP[KeyReaper<br/>hourly cleanup]
    end

    API --> SVC
    SVC -->|SERIALIZABLE tx per phase| PG[(PostgreSQL<br/>source of truth)]
    SVC -->|charge + its own idempotency key| PAY[Payment provider<br/>Stripe-like, faked here]
    ENQ -->|read + delete staged_jobs| PG
    ENQ -->|enqueue| Q[[Job queue<br/>receipt email]]
    REAP -->|delete old keys| PG
```

Why this shape: the app is stateless, so any replica can serve any retry. **All correctness state lives in Postgres.** The payment provider is the only external side effect, so it is isolated behind one call with its own idempotency key.

## 3. Data model

```mermaid
erDiagram
    users ||--o{ idempotency_keys : owns
    users ||--o{ rides : books
    idempotency_keys ||--o| rides : "created (SET NULL on delete)"
    rides ||--o{ audit_records : "audited by"

    idempotency_keys {
        bigint id PK
        text idempotency_key "UNIQUE per user"
        jsonb request_params "compared on retry"
        text recovery_point "started | ride_created | charge_created | finished"
        timestamptz locked_at "NULL = free"
        int response_code "stored answer"
        jsonb response_body "replayed on retry"
    }
    rides {
        bigint id PK
        text stripe_charge_id "UNIQUE"
        bigint idempotency_key_id FK
    }
    staged_jobs {
        bigint id PK
        text job_name
        jsonb job_args
    }
```

Constraints that do the real work:
- `UNIQUE (user_id, idempotency_key)`: two racing inserts of the same key cannot both succeed.
- `UNIQUE (user_id, idempotency_key_id)` on `rides`: one key can never produce two rides.
- `UNIQUE stripe_charge_id`: one charge belongs to one ride.

## 4. Request flow (happy path)

```mermaid
sequenceDiagram
    participant C as Client
    participant S as RideService
    participant DB as Postgres
    participant P as Payment provider

    C->>S: POST /rides (Idempotency-Key: K)
    S->>DB: tx1 SERIALIZABLE: insert/find key K, lock it (locked_at=now), recovery_point=started
    S->>DB: tx2 SERIALIZABLE: insert ride + audit record, recovery_point=ride_created
    S->>P: charge (provider idempotency key derived from K)
    P-->>S: charge id
    S->>DB: tx3 SERIALIZABLE: save charge id, recovery_point=charge_created
    S->>DB: tx4 SERIALIZABLE: stage receipt job, store response, recovery_point=finished, unlock
    S-->>C: 201 + ride
    Note over C,S: A later retry with K returns the stored response<br/>with header Idempotent-Replayed: true. No side effects.
```

Rules:
- Each phase commits its database work **and** the next recovery point in the same transaction.
- **No transaction is held open across the payment call.** Holding row locks over a network call is how you exhaust the connection pool.
- A retry reads `recovery_point` and resumes at that step. It never repeats a finished step.

## 5. Failure modes (the interview section)

| Failure | What happens | Why it is safe |
|---|---|---|
| Client retries after timeout, request already finished | Stored response replayed, `Idempotent-Replayed: true` | Response saved in the same tx as `finished` |
| Same key, different body | 409 | `request_params` compared on every retry |
| Two identical requests at once | One takes the lock; the other gets 409 (or a replay) | Unique index + `locked_at` + SERIALIZABLE |
| Server crashes after provider charged, before we saved the charge id | Lock expires after the timeout; retry calls the provider again with the **same provider idempotency key** and gets the same charge | Provider-side idempotency makes the repeat call a no-op |
| Server crashes mid-request | Key keeps its lock until `rides.lock-timeout-seconds` (90s), then the retry resumes | Dead processes cannot unlock; the timeout does it |
| Card declined | Final 402, stored, replayed without calling the provider again | Decline is a permanent answer |
| Provider outage | 503, lock released, key not finished; retry resumes | Transient error is not stored as an answer |
| Serialization failure / deadlock / unique violation | Mapped to 409; client retries | Postgres aborted one of the racers by design |
| Crash after commit, before the receipt is sent | `staged_jobs` row survives; enqueuer sends it later | Transactional outbox |
| Enqueuer crashes after enqueue, before delete | Receipt sent twice | Outbox is at-least-once, so the consumer must be idempotent |

## 6. Why these choices (trade-offs)

| Decision | Chosen | Alternative | Reason |
|---|---|---|---|
| Source of truth | Postgres | Redis lock + DB | One system to reason about; commit gives atomicity. Redis locks add a second failure domain. |
| Isolation | SERIALIZABLE per phase | READ COMMITTED + row locks | Simpler proof of correctness; cost is retries on conflict, which clients already do. |
| Step boundaries | Several short transactions | One big transaction | Cannot hold a transaction across the payment call. |
| Lock | `locked_at` + timeout | Advisory locks / `SELECT FOR UPDATE` | Survives crashes and works across replicas without a held connection. Cost: up to 90s stall after a crash. |
| Side effects | Transactional outbox | Send email inside the request | Never sends for a ride that rolled back; never loses one that committed. |
| Cleanup | Hourly reaper, `ON DELETE SET NULL` | Keep keys forever | Bounds table size; rides survive key deletion. |

## 7. Scaling and next steps

- **Throughput:** app is stateless, so add replicas. The bottleneck is Postgres write rate on `idempotency_keys`.
- **Table growth:** partition `idempotency_keys` by `created_at` and drop old partitions instead of `DELETE`.
- **Hot keys:** a client hammering one key gets 409s; add client-side backoff with jitter.
- **Outbox at scale:** replace polling with `FOR UPDATE SKIP LOCKED` workers or CDC (Debezium) to Kafka.
- **Observability:** metrics for replays, 409 rate, lock-timeout recoveries, outbox lag.
- **Real provider:** key TTLs and error semantics differ; contract-test against the real API.

## 8. Interview one-liner

"Treat the request as a state machine persisted in Postgres. Every step commits its work and its next state atomically, external calls carry their own idempotency key, and side effects go through an outbox. A retry resumes; it never repeats."
