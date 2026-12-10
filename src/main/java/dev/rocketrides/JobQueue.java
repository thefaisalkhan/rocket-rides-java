package dev.rocketrides;

public interface JobQueue {
    void enqueue(String jobName, String argsJson);
}
