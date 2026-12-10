package dev.rocketrides;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Deletes old idempotency keys so the table does not become a permanent archive.
 * rides.idempotency_key_id is ON DELETE SET NULL, so reaping a key never deletes a ride.
 */
@Component
public class KeyReaper {
    private final JdbcTemplate jdbc;
    private final int retentionHours;

    public KeyReaper(JdbcTemplate jdbc, @Value("${rides.key-retention-hours}") int retentionHours) {
        this.jdbc = jdbc;
        this.retentionHours = retentionHours;
    }

    @Scheduled(fixedDelay = 3_600_000)
    void tick() {
        reap(Duration.ofHours(retentionHours));
    }

    /** @return how many keys were deleted */
    public int reap(Duration retention) {
        return jdbc.update("DELETE FROM idempotency_keys WHERE created_at < now() - make_interval(secs => ?)",
                (double) retention.toSeconds());
    }
}
