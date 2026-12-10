# Rocket Rides in Java: idempotency keys in Postgres

A Java / Spring Boot rebuild of the design in Brandur Leach's
[Implementing Stripe-like Idempotency Keys in Postgres](https://brandur.org/idempotency-keys).
Retrying `POST /rides` with the same `Idempotency-Key` never creates a second ride and never charges the card twice,
even when the server crashes halfway through, two identical requests race, or the payment provider fails.

The design and the Rocket Rides example are Brandur's. This repo is a Java implementation of it, built as a learning project to understand the pattern.
The payment provider is a fake that behaves like Stripe's idempotency; no real money or Stripe account is involved.

## How it works

Full system-design write-up (requirements, architecture, data model, failure modes, trade-offs): [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)

A request is a forward-only state machine. Every step commits its database work **and** the next recovery point in
one SERIALIZABLE transaction, so a retry resumes exactly where the last attempt stopped.

```mermaid
stateDiagram-v2
    [*] --> started: key inserted + locked
    started --> ride_created: ride + audit record
    ride_created --> charge_created: Stripe charge, charge id saved
    charge_created --> finished: receipt job staged, answer stored
    ride_created --> finished: card declined (402)
    finished --> [*]: later retries replay the stored answer
```

| Situation | What happens |
|---|---|
| Same key and body again | Stored answer replayed, header `Idempotent-Replayed: true`, no side effects |
| Same key, different body | 409 |
| Two identical requests at once | One wins; the other gets 409 (or a replay) and retries safely |
| Crash after Stripe charged, before we saved it | Lock expires; retry calls Stripe with the **same Stripe idempotency key** and gets the same charge |
| Card declined | Final 402, replayed on retry without calling Stripe again |
| Stripe outage | 503 and the lock is released; retry with the same key resumes |
| Receipt email | Staged in `staged_jobs` inside the final transaction (transactional outbox) |
| Old keys | Reaper deletes them; rides survive (`ON DELETE SET NULL`) |

## Run it

Needs Java 21, Maven and Postgres 16 (or Docker).

```bash
docker compose up -d db                # or point DB_URL at your own Postgres
mvn test                               # 15 tests against a real Postgres (DB_URL defaults to localhost:5432/rides)
DEBUG_ENDPOINTS=true mvn spring-boot:run
./demo.sh                              # walks through every scenario above
```

```bash
curl -i -X POST localhost:8080/rides \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: my-first-key' \
  -d '{"origin":{"lat":19.0760,"lon":72.8777},"target":{"lat":18.5204,"lon":73.8567}}'
```

`demo-output.txt` holds the output of one real run of `demo.sh`.

## Tests

![15 tests passing](docs/mvn-test-15-passing.png)

`RocketRidesTest` runs the real app over HTTP against a real Postgres, with a fault injector that "kills" the process
at named points (after the ride is created, after Stripe charges, after the charge is recorded).

Covered: first request, replay, params mismatch, distinct keys, bad input, 8 simultaneous identical requests
(exactly one ride and one charge), three crash points, lock held after a crash, declined card, Stripe outage,
outbox enqueue-once, no receipt on failure, reaper keeps rides.

## Decisions that differ from, or add to, the article

- **Stripe outage is retryable.** The article's code returns 503 but also finishes the key, which would replay the 503
  forever. Here a 503 leaves the key unfinished and unlocked.
- **The Stripe call is outside any database transaction.** Holding a SERIALIZABLE transaction open across a network call
  is a bad idea; safety comes from Stripe's own idempotency key instead.
- **All concurrency failures map to 409:** serialization failure, deadlock and unique violation each showed up in testing.
- The JVM time zone is pinned to UTC because Postgres rejects some JVM zone aliases such as `Asia/Calcutta`.

## Known limitations

- The payment provider and the job queue are in-memory fakes behind interfaces (`StripeClient`, `JobQueue`).
- No "completer" for abandoned requests (the article's stretch goal).
- A declined card leaves a `rides` row with no charge; a real system would mark it failed or void it.
- Params are compared as parsed JSON, so `40` and `40.0` count as different. Canonicalize numbers in production.
- Authentication is a stub (`X-User-Email` header). `DEBUG_ENDPOINTS` must stay off in any public deployment.
- The Dockerfile has not been built in my environment (no Docker daemon); the jar and tests have.

See `LEARNINGS.md` for what building this taught me.
