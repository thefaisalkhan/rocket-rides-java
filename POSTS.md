# Post drafts (edit freely; replace the link and add your own numbers)

## LinkedIn

I studied Brandur's "Rocket Rides" idempotency-key article, then built a Java + Spring Boot version with Claude as my pair programmer and tried hard to break it.

The problem: a client retries a "create ride and charge the card" request. The server must never charge twice, even if it crashes mid-request.

The approach: split the request into steps. Each step commits its work and a recovery point in one SERIALIZABLE Postgres transaction, so a retry resumes where the last attempt stopped. The Stripe call (a fake that behaves like Stripe's idempotency) uses its own idempotency key.

What I tested, against a real Postgres:
- 8 identical requests at the same instant: 1 ride, 1 charge
- Process "killed" right after the payment provider took the money but before I saved it: the retry gets the same charge, no double charge
- Declined card: final answer, replayed without calling the provider again
- Provider outage: 503, then the retry succeeds

What surprised me: concurrency failed in three different ways (serialization failure, deadlock, unique violation), and a crashed request keeps its lock until a timeout.

15 tests, code and write-up: <GITHUB LINK>
Design credit: Brandur Leach, brandur.org/idempotency-keys

#backend #java #springboot #postgres #distributedsystems

## X thread

1/ Retries are normal in distributed systems. Charging a card twice is not. I built Brandur's idempotency-key design in Java + Postgres (pairing with Claude) and tried to break it. Thread:

2/ The idea: a request is a state machine: started -> ride_created -> charge_created -> finished. Each step commits its work AND the next state in one transaction. A retry resumes, it never repeats.

3/ The scary window: the payment provider took the money, my server died before saving it. I killed the process at exactly that point in a test. The retry reused the provider's idempotency key and got the same charge. 1 charge.

4/ 8 identical requests at once: 1 ride, 1 charge. Losers get 409 or a replay of the winner's answer.

5/ Surprises: concurrency fails three ways (serialization, deadlock, unique violation). A crashed request holds its lock until a timeout. A race can return 201 to several callers. The outbox is at-least-once, so consumers must be idempotent too.

6/ Code, tests and what I learned: <GITHUB LINK>  Credit for the design: @brandur's article.

## Do not claim
- That it handles real payments or was run with real Stripe. The provider is a fake.
- Production numbers. Add only measurements you actually run.
