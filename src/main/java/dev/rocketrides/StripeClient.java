package dev.rocketrides;

/** The foreign API we must never double-call for the same logical charge. */
public interface StripeClient {
    /** @param idempotencyKey Stripe's own idempotency key: same key means same charge, even across retries. */
    String charge(long amountCents, String currency, String customerId, String idempotencyKey);

    /** Permanent failure: retrying will never succeed. */
    class CardDeclinedException extends RuntimeException {
        public CardDeclinedException(String m) { super(m); }
    }

    /** Transient failure: the client should retry later. */
    class StripeUnavailableException extends RuntimeException {
        public StripeUnavailableException(String m) { super(m); }
    }
}
