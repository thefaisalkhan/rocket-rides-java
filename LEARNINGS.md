# What I learned building this

## The core idea in one line
Break one risky multi-step request into steps that each commit "my work + where I am" together, and make every outside
call safe to repeat. A retry then simply continues.

## Things that surprised me while building it
1. **Concurrency does not fail in one way.** Eight racing requests produced serialization failures, deadlock aborts and
   unique-key violations. My first version only mapped one of them to 409 and the test returned 503s. Treat the whole
   family as "someone else is working on this key, retry".
2. **A crashed request still holds its lock.** A dead process cannot unlock, so the key stays locked until a timeout.
   An immediate retry gets 409. That is correct, and it is why the lock timeout exists.
3. **After a crash, the retry calls Stripe again.** Our idempotency is only as strong as the downstream's. The retry is
   safe because the same Stripe idempotency key returns the same charge. Without that, the design double-charges.
4. **Never hold a transaction across a network call.** The Stripe call sits between two short transactions.
5. **A race can return 201 to several callers.** Late arrivals get a replay of the winner's answer, not a new ride.
   The invariant is one ride and one charge, not one 201.
6. **A declined card is a final answer; an outage is not.** Replaying a stored 503 forever would be a bug, so the two
   cases are handled differently. The article's own code mixes them up.
7. **The outbox is at-least-once.** A crash between "enqueue" and "delete" sends the job twice, so receipt handlers must be
   idempotent too. Idempotency is a property of the whole chain.
8. **Fault injection beat ordinary unit tests.** A switch that throws an `Error` at a named point (so no cleanup runs, like
   `kill -9`) proved the recovery logic far better than mocks.
9. **Environment trap:** the Postgres driver sends the JVM time zone, and `Asia/Calcutta` was rejected. Pin UTC.
10. **Honest edge cases found while writing the demo:** a declined card leaves an uncharged ride row, and `40` vs `40.0`
    request params compare as different.

## How to talk about it in an interview
- "Retries are the default in distributed systems, so write endpoints must be repeatable. I stored a recovery point in the
  same transaction as each step's work, so a crash resumes instead of repeats."
- "Where exactly can this double-charge? Between the Stripe call and saving the charge id. Stripe's own idempotency key
  closes that gap, so I tested it by killing the process at that exact point."
- "What if two requests race? SERIALIZABLE transactions plus a unique key; the loser gets 409 and retries."
- "What would you add next?" The completer for abandoned requests, a failed state for declined rides, real Stripe test mode,
  Testcontainers in CI, metrics per phase, and canonical JSON for param comparison.

## Reuse
The same pattern applies to: payment webhooks, order creation in your Kafka/Spring services, any "create and notify" flow.
