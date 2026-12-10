package dev.rocketrides;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Component;

/**
 * In-memory stand-in for Stripe. Like the real one it is idempotent on the key we send,
 * and it can be told to fail so the tests can exercise the failure paths.
 */
@Component
public class FakeStripeClient implements StripeClient {
    private final Map<String, String> chargesByKey = new ConcurrentHashMap<>();
    private final AtomicInteger apiCalls = new AtomicInteger();
    private volatile boolean declineNext;
    private volatile boolean unavailableNext;

    @Override
    public String charge(long amountCents, String currency, String customerId, String idempotencyKey) {
        apiCalls.incrementAndGet();
        if (unavailableNext) {
            unavailableNext = false;
            throw new StripeUnavailableException("stripe is down");
        }
        if (declineNext) {
            declineNext = false;
            throw new CardDeclinedException("card declined");
        }
        return chargesByKey.computeIfAbsent(idempotencyKey, k -> "ch_" + UUID.randomUUID());
    }

    public void declineNext() { declineNext = true; }
    public void unavailableNext() { unavailableNext = true; }
    /** Distinct charges that actually exist at "Stripe". The number that must never exceed one per ride. */
    public int chargeCount() { return chargesByKey.size(); }
    public int apiCalls() { return apiCalls.get(); }

    public void reset() {
        chargesByKey.clear();
        apiCalls.set(0);
        declineNext = false;
        unavailableNext = false;
    }
}
