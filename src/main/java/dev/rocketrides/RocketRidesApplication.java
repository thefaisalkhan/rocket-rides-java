package dev.rocketrides;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
public class RocketRidesApplication {
    public static void main(String[] args) {
        // Postgres rejects some JVM zone aliases (for example Asia/Calcutta). Store and compare in UTC.
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"));
        SpringApplication.run(RocketRidesApplication.class, args);
    }

    /** Background workers (enqueuer, reaper). Tests switch them off to stay deterministic. */
    @Configuration
    @EnableScheduling
    @ConditionalOnProperty(name = "rides.scheduling.enabled", havingValue = "true", matchIfMissing = true)
    static class SchedulingConfig {}
}
