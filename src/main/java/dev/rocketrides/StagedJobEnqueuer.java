package dev.rocketrides;

import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Moves committed rows from staged_jobs onto the real queue (transactional outbox).
 * Delivery is at-least-once: if the process dies after enqueue but before the delete commits,
 * the job is enqueued again. Job handlers must therefore be idempotent too.
 */
@Component
public class StagedJobEnqueuer {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final JobQueue queue;

    public StagedJobEnqueuer(JdbcTemplate jdbc, TransactionTemplate tx, JobQueue queue) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.queue = queue;
    }

    @Scheduled(fixedDelay = 1000)
    void tick() {
        drain();
    }

    /** @return how many jobs were moved */
    public int drain() {
        Integer moved = tx.execute(status -> {
            // SKIP LOCKED lets several enqueuers run side by side without handing out the same job twice.
            List<Map<String, Object>> jobs = jdbc.queryForList("""
                    SELECT id, job_name, job_args::text AS args FROM staged_jobs
                    ORDER BY id LIMIT 100 FOR UPDATE SKIP LOCKED
                    """);
            for (Map<String, Object> job : jobs) {
                queue.enqueue((String) job.get("job_name"), (String) job.get("args"));
                jdbc.update("DELETE FROM staged_jobs WHERE id = ?", job.get("id"));
            }
            return jobs.size();
        });
        return moved == null ? 0 : moved;
    }
}
