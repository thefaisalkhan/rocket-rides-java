package dev.rocketrides;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * Simulates the process dying at a named point. Nothing is armed in production.
 * A SimulatedCrash is an Error, so no cleanup code runs, like a kill -9.
 */
@Component
public class FaultInjector {
    private final Set<String> armed = ConcurrentHashMap.newKeySet();

    public void arm(String point) { armed.add(point); }
    public void clear() { armed.clear(); }

    public void point(String name) {
        if (armed.remove(name)) {
            throw new SimulatedCrash(name);
        }
    }

    public static class SimulatedCrash extends Error {
        public SimulatedCrash(String point) { super("simulated crash at " + point); }
    }
}
