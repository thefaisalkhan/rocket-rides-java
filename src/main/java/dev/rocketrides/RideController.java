package dev.rocketrides;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class RideController {
    private final RideService rides;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public RideController(RideService rides, JdbcTemplate jdbc, ObjectMapper mapper) {
        this.rides = rides;
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /**
     * POST /rides with an Idempotency-Key header. X-User-Email stands in for real authentication.
     * Retrying with the same key and body is always safe.
     */
    @PostMapping("/rides")
    public ResponseEntity<JsonNode> create(
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "X-User-Email", defaultValue = "test@example.com") String email,
            @RequestBody JsonNode body,
            HttpServletRequest request) {

        if (idempotencyKey.isBlank() || idempotencyKey.length() > 100) {
            return error(HttpStatus.BAD_REQUEST, "Idempotency-Key must be 1 to 100 characters");
        }
        if (!validCoordinates(body)) {
            return error(HttpStatus.BAD_REQUEST, "body needs origin and target, each with numeric lat and lon");
        }
        List<Long> users = jdbc.queryForList("SELECT id FROM users WHERE email = ?", Long.class, email);
        if (users.isEmpty()) {
            return error(HttpStatus.UNAUTHORIZED, "unknown user");
        }

        RideService.Result result = rides.create(users.get(0), idempotencyKey, body, "/rides", request.getRemoteAddr());

        ResponseEntity.BodyBuilder response = ResponseEntity.status(result.status());
        if (result.replayed()) {
            response.header("Idempotent-Replayed", "true");
        }
        return response.body(result.body());
    }

    private static boolean validCoordinates(JsonNode body) {
        for (String point : new String[]{"origin", "target"}) {
            JsonNode p = body.get(point);
            if (p == null || !p.path("lat").isNumber() || !p.path("lon").isNumber()) {
                return false;
            }
        }
        return true;
    }

    // ---- error mapping ---------------------------------------------------------------------------

    @ExceptionHandler(IdempotencyConflictException.class)
    ResponseEntity<JsonNode> conflict(IdempotencyConflictException e) {
        return error(HttpStatus.CONFLICT, e.getMessage());
    }

    /**
     * Postgres aborted one of two racing transactions (serialization failure, deadlock or unique violation).
     * All of these mean "someone else is working on this key": the client retries and gets the winner's answer.
     */
    @ExceptionHandler({ConcurrencyFailureException.class, DuplicateKeyException.class})
    ResponseEntity<JsonNode> serializationFailure(RuntimeException e) {
        return error(HttpStatus.CONFLICT, "a concurrent request with this key won the race; retry");
    }

    @ExceptionHandler(StripeClient.StripeUnavailableException.class)
    ResponseEntity<JsonNode> stripeDown(StripeClient.StripeUnavailableException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", "2")
                .body(errorBody("payment provider unavailable; retry with the same Idempotency-Key"));
    }

    @ExceptionHandler(TransientDataAccessException.class)
    ResponseEntity<JsonNode> transientDb(TransientDataAccessException e) {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "temporary database problem; retry");
    }

    private ResponseEntity<JsonNode> error(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(errorBody(message));
    }

    private ObjectNode errorBody(String message) {
        return mapper.createObjectNode().put("error", message);
    }
}
