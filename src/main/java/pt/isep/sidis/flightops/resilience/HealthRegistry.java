package pt.isep.sidis.flightops.resilience;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import pt.isep.sidis.flightops.common.metrics.FlightOpsMetrics;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/** Every remote instance this instance talks to, with its health / circuit breaker state. */
@Component
public class HealthRegistry {

    private final Map<String, EndpointHealth> endpoints = new LinkedHashMap<>();
    private final List<Consumer<EndpointHealth>> reachableListeners = new CopyOnWriteArrayList<>();
    private final int failureThreshold;
    private final Duration openDuration;
    private final Duration maxOpenDuration;
    private final Clock clock;
    private final FlightOpsMetrics metrics;

    public HealthRegistry(@Value("${sidis.resilience.circuit.failure-threshold:3}") int failureThreshold,
                          @Value("${sidis.resilience.circuit.open-duration-ms:10000}") long openDurationMs,
                          @Value("${sidis.resilience.circuit.max-open-duration-ms:60000}") long maxOpenDurationMs,
                          FlightOpsMetrics metrics) {
        this.failureThreshold = failureThreshold;
        this.openDuration = Duration.ofMillis(openDurationMs);
        this.maxOpenDuration = Duration.ofMillis(maxOpenDurationMs);
        this.clock = Clock.systemUTC();
        this.metrics = metrics;
    }

    public EndpointHealth register(String group, String url) {
        return register(group, url, "/actuator/health");
    }

    /** @param healthPath what the active health check asks ({@link HealthChecker}) */
    public synchronized EndpointHealth register(String group, String url, String healthPath) {
        return endpoints.computeIfAbsent(url, u -> {
            EndpointHealth health = new EndpointHealth(group, u, healthPath, failureThreshold, openDuration, maxOpenDuration, clock);
            health.onReachable(() -> reachableListeners.forEach(listener -> listener.accept(health)));
            metrics.registerHealthGauge(group, u, () -> health.snapshot().healthy());
            return health;
        });
    }

    /** Called when an instance answers for the first time, or again after being down. */
    public void onReachable(Consumer<EndpointHealth> listener) {
        reachableListeners.add(listener);
    }

    /** Forgets an instance that left the cluster (Kubernetes scaled it down). */
    public synchronized void unregister(String url) {
        if (endpoints.remove(url) != null) {
            metrics.removeHealthGauge(url);
        }
    }

    public synchronized List<EndpointHealth> all() {
        return new ArrayList<>(endpoints.values());
    }

    public List<EndpointHealth.Snapshot> snapshot() {
        return all().stream().map(EndpointHealth::snapshot).toList();
    }
}
