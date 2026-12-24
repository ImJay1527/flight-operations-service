package pt.isep.sidis.flightops.saga;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import java.time.Duration;
import java.time.Instant;

/**
 * Metrics of the SFO saga (Assignment 3, WP2), with the names the shared Grafana dashboard and the "compensation rate"
 * alert use. A saga may start on one replica and end on another, so only the sum over the replicas means something.
 */
public class SagaMetrics {

    private final Counter started;
    private final Counter refused;
    private final Counter completed;
    private final Counter compensated;
    private final Counter cancelled;
    private final Timer completedDuration;
    private final Timer compensatedDuration;

    public SagaMetrics(MeterRegistry registry) {
        started = Counter.builder("sfo.saga.started").description("SFO sagas started").register(registry);
        refused = Counter.builder("sfo.saga.refused")
                .description("SFO sagas that ended in T1 with nothing to compensate").register(registry);
        completed = Counter.builder("sfo.saga.completed").description("SFO sagas that ended SCHEDULED").register(registry);
        compensated = Counter.builder("sfo.saga.compensated")
                .description("SFO sagas that ended REJECTED after compensating").register(registry);
        cancelled = Counter.builder("sfo.saga.cancelled")
                .description("Cancelled flights whose slot and aircraft were released").register(registry);
        completedDuration = duration(registry, "completed");
        compensatedDuration = duration(registry, "compensated");
    }

    private static Timer duration(MeterRegistry registry, String outcome) {
        return Timer.builder("sfo.saga.duration")
                .description("From the start of an SFO saga to its end, compensations included")
                .tag("outcome", outcome)
                .publishPercentileHistogram()
                .serviceLevelObjectives(Duration.ofSeconds(5))   // docs/slo.md: a bucket at exactly 5 s
                .maximumExpectedValue(Duration.ofMinutes(2))   // a command may be sent again after 30 s
                .register(registry);
    }

    void started() {
        started.increment();
    }

    void refused() {
        refused.increment();
    }

    void cancelled() {
        cancelled.increment();
    }

    void completed(SfoSaga saga) {
        completed.increment();
        completedDuration.record(Duration.between(saga.createdAt(), Instant.now()));
    }

    void compensated(SfoSaga saga) {
        compensated.increment();
        compensatedDuration.record(Duration.between(saga.createdAt(), Instant.now()));
    }
}
