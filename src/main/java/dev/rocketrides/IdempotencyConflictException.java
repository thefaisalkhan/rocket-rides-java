package dev.rocketrides;

/** The request cannot proceed right now: same key in flight, or same key reused with different params. */
public class IdempotencyConflictException extends RuntimeException {
    public IdempotencyConflictException(String message) { super(message); }
}
