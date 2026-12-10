package dev.rocketrides;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "rides.scheduling.enabled=false")
class RocketRidesTest {

    static final String BODY = """
            {"origin":{"lat":19.0760,"lon":72.8777},"target":{"lat":18.5204,"lon":73.8567}}""";
    static final String OTHER_BODY = """
            {"origin":{"lat":19.0760,"lon":72.8777},"target":{"lat":12.9716,"lon":77.5946}}""";

    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired FakeStripeClient stripe;
    @Autowired FaultInjector faults;
    @Autowired InMemoryJobQueue queue;
    @Autowired StagedJobEnqueuer enqueuer;
    @Autowired KeyReaper reaper;

    @BeforeEach
    void clean() {
        jdbc.execute("TRUNCATE rides, audit_records, staged_jobs, idempotency_keys RESTART IDENTITY CASCADE");
        stripe.reset();
        faults.clear();
        queue.clear();
    }

    // ---- the contract ----------------------------------------------------------------------------

    @Test
    void firstRequestCreatesOneRideAndOneCharge() {
        ResponseEntity<JsonNode> r = post("key-1", BODY);

        assertThat(r.getStatusCode().value()).isEqualTo(201);
        assertThat(r.getBody().get("status").asText()).isEqualTo("confirmed");
        assertThat(count("rides")).isEqualTo(1);
        assertThat(count("audit_records")).isEqualTo(1);
        assertThat(stripe.chargeCount()).isEqualTo(1);
        assertThat(recoveryPoint("key-1")).isEqualTo("finished");
    }

    @Test
    void retryWithSameKeyReplaysTheStoredAnswer() {
        ResponseEntity<JsonNode> first = post("key-1", BODY);
        ResponseEntity<JsonNode> second = post("key-1", BODY);

        assertThat(second.getStatusCode().value()).isEqualTo(201);
        assertThat(second.getBody()).isEqualTo(first.getBody());
        assertThat(second.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(first.getHeaders().getFirst("Idempotent-Replayed")).isNull();
        assertThat(count("rides")).isEqualTo(1);
        assertThat(stripe.apiCalls()).isEqualTo(1);
    }

    @Test
    void sameKeyWithDifferentBodyIsRejected() {
        post("key-1", BODY);
        ResponseEntity<JsonNode> r = post("key-1", OTHER_BODY);

        assertThat(r.getStatusCode().value()).isEqualTo(409);
        assertThat(count("rides")).isEqualTo(1);
    }

    @Test
    void differentKeysAreDifferentRides() {
        post("key-1", BODY);
        post("key-2", BODY);

        assertThat(count("rides")).isEqualTo(2);
        assertThat(stripe.chargeCount()).isEqualTo(2);
    }

    @Test
    void missingOrOversizedKeyIsABadRequest() {
        assertThat(postRaw(null, BODY).getStatusCode().value()).isEqualTo(400);
        assertThat(post("k".repeat(101), BODY).getStatusCode().value()).isEqualTo(400);
        assertThat(post("key-1", "{\"origin\":{}}").getStatusCode().value()).isEqualTo(400);
        assertThat(count("rides")).isZero();
    }

    // ---- concurrency -----------------------------------------------------------------------------

    @Test
    void eightSimultaneousIdenticalRequestsCreateExactlyOneRideAndOneCharge() throws Exception {
        int n = 8;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            futures.add(pool.submit(() -> {
                go.await();
                return post("race-key", BODY).getStatusCode().value();
            }));
        }
        go.countDown();
        List<Integer> statuses = new ArrayList<>();
        for (Future<Integer> f : futures) {
            statuses.add(f.get());
        }
        pool.shutdown();

        assertThat(statuses).allMatch(s -> s == 201 || s == 409);
        assertThat(statuses).contains(201);
        assertThat(count("rides")).isEqualTo(1);
        assertThat(count("audit_records")).isEqualTo(1);
        assertThat(stripe.chargeCount()).isEqualTo(1);

        // Whoever got 409 retries and now gets the winner's answer.
        ResponseEntity<JsonNode> retry = post("race-key", BODY);
        assertThat(retry.getStatusCode().value()).isEqualTo(201);
        assertThat(retry.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
    }

    // ---- crashes between phases ------------------------------------------------------------------

    @Test
    void crashAfterRideCreatedResumesAtTheChargeStep() {
        faults.arm("after_ride_created");
        assertThat(post("key-1", BODY).getStatusCode().is5xxServerError()).isTrue();
        assertThat(recoveryPoint("key-1")).isEqualTo("ride_created");

        expireLock("key-1");
        ResponseEntity<JsonNode> retry = post("key-1", BODY);

        assertThat(retry.getStatusCode().value()).isEqualTo(201);
        assertThat(count("rides")).isEqualTo(1);
        assertThat(count("audit_records")).isEqualTo(1);
        assertThat(stripe.chargeCount()).isEqualTo(1);
    }

    @Test
    void crashAfterStripeChargedButBeforeSavingNeverChargesTwice() {
        faults.arm("after_stripe_charge");
        assertThat(post("key-1", BODY).getStatusCode().is5xxServerError()).isTrue();
        assertThat(stripe.chargeCount()).isEqualTo(1);                // the money moved...
        assertThat(recoveryPoint("key-1")).isEqualTo("ride_created"); // ...but we never recorded it

        expireLock("key-1");
        ResponseEntity<JsonNode> retry = post("key-1", BODY);

        assertThat(retry.getStatusCode().value()).isEqualTo(201);
        assertThat(stripe.apiCalls()).isEqualTo(2);       // we did call Stripe again...
        assertThat(stripe.chargeCount()).isEqualTo(1);    // ...and Stripe returned the same charge
        assertThat(count("rides")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT stripe_charge_id FROM rides", String.class)).startsWith("ch_");
    }

    @Test
    void crashAfterChargeRecordedResumesAtFinish() {
        faults.arm("after_charge_recorded");
        assertThat(post("key-1", BODY).getStatusCode().is5xxServerError()).isTrue();
        assertThat(recoveryPoint("key-1")).isEqualTo("charge_created");

        expireLock("key-1");
        ResponseEntity<JsonNode> retry = post("key-1", BODY);

        assertThat(retry.getStatusCode().value()).isEqualTo(201);
        assertThat(stripe.apiCalls()).isEqualTo(1);       // Stripe was not called again
        assertThat(count("staged_jobs")).isEqualTo(1);
    }

    @Test
    void aCrashedRequestKeepsItsLockUntilTheTimeout() {
        faults.arm("after_ride_created");
        post("key-1", BODY);

        // A dead process cannot release its lock, so an immediate retry is told to wait.
        assertThat(post("key-1", BODY).getStatusCode().value()).isEqualTo(409);

        expireLock("key-1");
        assertThat(post("key-1", BODY).getStatusCode().value()).isEqualTo(201);
    }

    // ---- foreign-call failures -------------------------------------------------------------------

    @Test
    void declinedCardIsFinalAndReplayedWithoutCallingStripeAgain() {
        stripe.declineNext();
        ResponseEntity<JsonNode> first = post("key-1", BODY);
        ResponseEntity<JsonNode> second = post("key-1", BODY);

        assertThat(first.getStatusCode().value()).isEqualTo(402);
        assertThat(second.getStatusCode().value()).isEqualTo(402);
        assertThat(second.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(stripe.apiCalls()).isEqualTo(1);
        assertThat(stripe.chargeCount()).isZero();
    }

    @Test
    void stripeOutageIsRetryableAndReleasesTheLock() {
        stripe.unavailableNext();
        ResponseEntity<JsonNode> first = post("key-1", BODY);

        assertThat(first.getStatusCode().value()).isEqualTo(503);
        assertThat(first.getHeaders().getFirst("Retry-After")).isNotNull();
        assertThat(recoveryPoint("key-1")).isEqualTo("ride_created");

        ResponseEntity<JsonNode> retry = post("key-1", BODY);   // immediately, no lock timeout needed
        assertThat(retry.getStatusCode().value()).isEqualTo(201);
        assertThat(count("rides")).isEqualTo(1);
        assertThat(stripe.chargeCount()).isEqualTo(1);
    }

    // ---- outbox and reaper -----------------------------------------------------------------------

    @Test
    void receiptJobIsStagedWithTheRideAndEnqueuedOnce() {
        post("key-1", BODY);
        assertThat(count("staged_jobs")).isEqualTo(1);
        assertThat(queue.jobs()).isEmpty();

        assertThat(enqueuer.drain()).isEqualTo(1);
        assertThat(enqueuer.drain()).isZero();
        assertThat(queue.jobs()).hasSize(1);
        assertThat(queue.jobs().get(0)).startsWith("send_ride_receipt");
        assertThat(count("staged_jobs")).isZero();
    }

    @Test
    void failedChargeStagesNoReceipt() {
        stripe.declineNext();
        post("key-1", BODY);
        assertThat(count("staged_jobs")).isZero();
    }

    @Test
    void reaperDeletesOldKeysButKeepsTheRide() {
        post("key-1", BODY);
        post("key-2", BODY);
        jdbc.update("UPDATE idempotency_keys SET created_at = now() - interval '100 hours' WHERE idempotency_key = 'key-1'");

        assertThat(reaper.reap(Duration.ofHours(72))).isEqualTo(1);

        assertThat(count("idempotency_keys")).isEqualTo(1);
        assertThat(count("rides")).isEqualTo(2);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM rides WHERE idempotency_key_id IS NULL", Integer.class)).isEqualTo(1);
    }

    // ---- helpers ---------------------------------------------------------------------------------

    private ResponseEntity<JsonNode> post(String key, String body) {
        return postRaw(key, body);
    }

    private ResponseEntity<JsonNode> postRaw(String key, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (key != null) {
            headers.set("Idempotency-Key", key);
        }
        return http.exchange("/rides", HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class);
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    private String recoveryPoint(String key) {
        return jdbc.queryForObject(
                "SELECT recovery_point FROM idempotency_keys WHERE idempotency_key = ?", String.class, key);
    }

    /** Pretend the lock timeout has passed. */
    private void expireLock(String key) {
        jdbc.update("UPDATE idempotency_keys SET locked_at = now() - interval '10 minutes' WHERE idempotency_key = ?", key);
    }
}
