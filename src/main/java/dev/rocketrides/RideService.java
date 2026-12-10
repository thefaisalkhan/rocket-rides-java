package dev.rocketrides;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Creates a ride and charges the user exactly once, however many times the client retries.
 *
 * The request is a forward-only state machine. Each step commits its own database work and
 * the next recovery point in ONE transaction, so a retry resumes exactly where the last
 * attempt stopped:
 *
 *   started -> ride_created -> charge_created -> finished
 */
@Service
public class RideService {
    private static final Logger log = LoggerFactory.getLogger(RideService.class);

    static final String STARTED = "started";
    static final String RIDE_CREATED = "ride_created";
    static final String CHARGE_CREATED = "charge_created";
    static final String FINISHED = "finished";

    private static final long RIDE_PRICE_CENTS = 2000;

    /** One row of idempotency_keys, as far as the state machine cares. */
    record Key(long id, String key, long userId, JsonNode params,
               String recoveryPoint, Integer responseCode, JsonNode responseBody) {
        Key at(String recoveryPoint) {
            return new Key(id, key, userId, params, recoveryPoint, responseCode, responseBody);
        }
        Key finished(int code, JsonNode body) {
            return new Key(id, key, userId, params, FINISHED, code, body);
        }
    }

    /** What the caller gets back. */
    public record Result(int status, JsonNode body, boolean replayed) {}

    private final JdbcTemplate jdbc;
    private final PlatformTransactionManager txManager;
    private final StripeClient stripe;
    private final FaultInjector faults;
    private final ObjectMapper mapper;
    private final int lockTimeoutSeconds;

    public RideService(JdbcTemplate jdbc, PlatformTransactionManager txManager, StripeClient stripe,
                       FaultInjector faults, ObjectMapper mapper,
                       @Value("${rides.lock-timeout-seconds}") int lockTimeoutSeconds) {
        this.jdbc = jdbc;
        this.txManager = txManager;
        this.stripe = stripe;
        this.faults = faults;
        this.mapper = mapper;
        this.lockTimeoutSeconds = lockTimeoutSeconds;
    }

    public Result create(long userId, String idempotencyKey, JsonNode params, String path, String originIp) {
        Key key = acquire(userId, idempotencyKey, params, path);

        if (FINISHED.equals(key.recoveryPoint())) {
            // The earlier request already finished: replay its stored answer, touch nothing.
            return new Result(key.responseCode(), key.responseBody(), true);
        }

        boolean crashed = false;
        boolean done = false;
        try {
            while (!FINISHED.equals(key.recoveryPoint())) {
                key = switch (key.recoveryPoint()) {
                    case STARTED -> createRide(key, originIp);
                    case RIDE_CREATED -> chargeCard(key);
                    case CHARGE_CREATED -> finish(key);
                    default -> throw new IllegalStateException("unknown recovery point " + key.recoveryPoint());
                };
            }
            done = true;
            return new Result(key.responseCode(), key.responseBody(), false);
        } catch (FaultInjector.SimulatedCrash e) {
            crashed = true; // a dead process cannot release its lock; the lock timeout has to do it
            throw e;
        } finally {
            if (!done && !crashed) {
                unlock(key.id());
            }
        }
    }

    // ---- phase 1: find or create the key, and take the lock -------------------------------------

    private Key acquire(long userId, String idempotencyKey, JsonNode params, String path) {
        return atomic(() -> {
            List<Object[]> found = jdbc.query("""
                    SELECT id, request_params::text, recovery_point, response_code, response_body::text,
                           (locked_at IS NOT NULL AND locked_at > now() - make_interval(secs => ?)) AS is_locked
                    FROM idempotency_keys WHERE user_id = ? AND idempotency_key = ?
                    """,
                    (rs, i) -> new Object[]{rs.getLong(1), rs.getString(2), rs.getString(3),
                            rs.getObject(4), rs.getString(5), rs.getBoolean(6)},
                    lockTimeoutSeconds, userId, idempotencyKey);

            if (found.isEmpty()) {
                Long id = jdbc.queryForObject("""
                        INSERT INTO idempotency_keys
                          (idempotency_key, locked_at, request_method, request_params, request_path,
                           recovery_point, user_id)
                        VALUES (?, now(), 'POST', ?::jsonb, ?, ?, ?) RETURNING id
                        """, Long.class, idempotencyKey, params.toString(), path, STARTED, userId);
                return new Key(id, idempotencyKey, userId, params, STARTED, null, null);
            }

            Object[] row = found.get(0);
            JsonNode storedParams = readJson((String) row[1]);
            if (!storedParams.equals(params)) {
                throw new IdempotencyConflictException(
                        "this idempotency key was already used with different request parameters");
            }
            Key key = new Key((Long) row[0], idempotencyKey, userId, storedParams, (String) row[2],
                    row[3] == null ? null : ((Number) row[3]).intValue(),
                    row[4] == null ? null : readJson((String) row[4]));
            if (FINISHED.equals(key.recoveryPoint())) {
                return key;
            }
            if ((Boolean) row[5]) {
                throw new IdempotencyConflictException("a request with this idempotency key is still in progress");
            }
            jdbc.update("UPDATE idempotency_keys SET locked_at = now(), last_run_at = now() WHERE id = ?", key.id());
            return key;
        });
    }

    // ---- phase 2: local bookkeeping, all or nothing ----------------------------------------------

    private Key createRide(Key key, String originIp) {
        Key next = atomic(() -> {
            JsonNode o = key.params().get("origin");
            JsonNode t = key.params().get("target");
            Long rideId = jdbc.queryForObject("""
                    INSERT INTO rides (idempotency_key_id, origin_lat, origin_lon, target_lat, target_lon, user_id)
                    VALUES (?, ?, ?, ?, ?, ?) RETURNING id
                    """, Long.class, key.id(),
                    o.get("lat").decimalValue(), o.get("lon").decimalValue(),
                    t.get("lat").decimalValue(), t.get("lon").decimalValue(), key.userId());
            jdbc.update("""
                    INSERT INTO audit_records (action, data, origin_ip, resource_id, resource_type, user_id)
                    VALUES ('rides.created', ?::jsonb, ?::inet, ?, 'ride', ?)
                    """, key.params().toString(), originIp, rideId, key.userId());
            setRecoveryPoint(key.id(), RIDE_CREATED);
            return key.at(RIDE_CREATED);
        });
        faults.point("after_ride_created");
        return next;
    }

    // ---- phase 3: the foreign call --------------------------------------------------------------

    private Key chargeCard(Key key) {
        long rideId = jdbc.queryForObject(
                "SELECT id FROM rides WHERE idempotency_key_id = ?", Long.class, key.id());
        String customerId = jdbc.queryForObject(
                "SELECT stripe_customer_id FROM users WHERE id = ?", String.class, key.userId());

        String chargeId;
        try {
            // Not inside a DB transaction: never hold a transaction open across a network call.
            // Stripe's own idempotency key makes a repeated call return the SAME charge.
            chargeId = stripe.charge(RIDE_PRICE_CENTS, "usd", customerId, "rocket-rides-atomic-" + key.id());
        } catch (StripeClient.CardDeclinedException e) {
            // A decline will never succeed on retry, so finish the key with an error answer.
            ObjectNode body = mapper.createObjectNode().put("error", "your card was declined");
            return atomic(() -> respond(key, 402, body));
        }
        // StripeUnavailableException propagates: transient, the key stays unfinished and is unlocked.

        faults.point("after_stripe_charge");

        Key next = atomic(() -> {
            jdbc.update("UPDATE rides SET stripe_charge_id = ? WHERE id = ?", chargeId, rideId);
            setRecoveryPoint(key.id(), CHARGE_CREATED);
            return key.at(CHARGE_CREATED);
        });
        faults.point("after_charge_recorded");
        return next;
    }

    // ---- phase 4: stage the side effects and store the answer -----------------------------------

    private Key finish(Key key) {
        return atomic(() -> {
            var ride = jdbc.queryForMap("SELECT id, stripe_charge_id FROM rides WHERE idempotency_key_id = ?", key.id());
            ObjectNode args = mapper.createObjectNode().put("ride_id", ((Number) ride.get("id")).longValue());
            // Transactional outbox: the receipt job exists only if this transaction commits.
            jdbc.update("INSERT INTO staged_jobs (job_name, job_args) VALUES ('send_ride_receipt', ?::jsonb)",
                    args.toString());
            ObjectNode body = mapper.createObjectNode()
                    .put("ride_id", ((Number) ride.get("id")).longValue())
                    .put("charge_id", (String) ride.get("stripe_charge_id"))
                    .put("status", "confirmed");
            return respond(key, 201, body);
        });
    }

    // ---- helpers ---------------------------------------------------------------------------------

    private Key respond(Key key, int code, JsonNode body) {
        jdbc.update("""
                UPDATE idempotency_keys
                SET recovery_point = ?, response_code = ?, response_body = ?::jsonb, locked_at = NULL
                WHERE id = ?
                """, FINISHED, code, body.toString(), key.id());
        return key.finished(code, body);
    }

    private void setRecoveryPoint(long keyId, String recoveryPoint) {
        jdbc.update("UPDATE idempotency_keys SET recovery_point = ? WHERE id = ?", recoveryPoint, keyId);
    }

    private void unlock(long keyId) {
        try {
            jdbc.update("UPDATE idempotency_keys SET locked_at = NULL WHERE id = ? AND recovery_point <> ?",
                    keyId, FINISHED);
        } catch (RuntimeException e) {
            log.warn("could not release lock on key {}; the lock timeout will", keyId, e);
        }
    }

    /** One atomic phase: SERIALIZABLE, so racing requests on the same key cannot both win. */
    private <T> T atomic(Supplier<T> work) {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return tx.execute(status -> work.get());
    }

    private JsonNode readJson(String json) {
        try {
            return mapper.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException("bad json in database", e);
        }
    }
}
