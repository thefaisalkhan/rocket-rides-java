# 3-minute demo video: shot list

Record on your own machine (screen + voice). Terminal font large, dark theme. Run `DEBUG_ENDPOINTS=true mvn spring-boot:run` in one terminal and `./demo.sh` in another. Keep the diagram from README open in a browser tab.

| Time | Show | Say |
|---|---|---|
| 0:00 | README diagram | "If a client retries a payment request, you must never charge twice. This is Brandur's idempotency-key design, rebuilt in Java." |
| 0:20 | demo.sh section 1 and 2 | "First request creates one ride and one charge. The retry with the same key replays the stored answer. Stripe was called once." |
| 0:50 | section 3 and 4 | "Same key, different body is rejected. Eight identical requests at once still make exactly one ride." |
| 1:20 | section 5 (pause on the 500, the 409, then the 201) | "I kill the server after the payment provider took the money but before I saved it. The retry calls the provider again with the same idempotency key and gets the same charge. Charges at Stripe stay at three." |
| 2:00 | section 6 and 7 | "A declined card is a final answer. An outage is retryable and releases the lock." |
| 2:20 | `RideService.java`, the `create` loop and `atomic` | "The core is a loop over recovery points. Each step is one serializable transaction." |
| 2:40 | `mvn test` showing 15 passing | "Fifteen tests against a real Postgres, including crashes at three points." |
| 2:55 | LEARNINGS.md | "Biggest lesson: our idempotency is only as strong as the downstream's." |

Upload to LinkedIn natively (better reach than a link) and X; put the GitHub link in the first comment.
