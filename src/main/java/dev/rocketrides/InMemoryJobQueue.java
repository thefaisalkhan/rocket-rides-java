package dev.rocketrides;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Stand-in for a real queue (SQS, Sidekiq, Kafka...). Records what it was given. */
@Component
public class InMemoryJobQueue implements JobQueue {
    private static final Logger log = LoggerFactory.getLogger(InMemoryJobQueue.class);
    private final List<String> jobs = new CopyOnWriteArrayList<>();

    @Override
    public void enqueue(String jobName, String argsJson) {
        jobs.add(jobName + " " + argsJson);
        log.info("job enqueued: {} {}", jobName, argsJson);
    }

    public List<String> jobs() { return jobs; }
    public void clear() { jobs.clear(); }
}
