package pt.isep.sidis.flightops.resilience;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryRegistry;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import pt.isep.sidis.flightops.common.exceptions.ServiceUnavailableException;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Resilience4j around every call to the Airports &amp; Routes service (Assignment 3, WP3; ADR 0016). The values are in
 * application.properties, instance "airports-routes": the group's (4 attempts, 55% over 18 calls, 800 ms) and ours.
 *
 * <pre>
 *   bulkhead ( retry ( circuit breaker ( one request to one instance, 800 ms ) ) )
 * </pre>
 *
 * <ul>
 *   <li>The circuit breaker is inside the retry: every attempt counts in its window, and once it opens the remaining
 *       attempts are not made (an open circuit is not retried).</li>
 *   <li>One circuit breaker for the whole service, not one per instance: a retry already moves to another instance,
 *       so what the breaker has to detect is that the service as a whole does not answer.</li>
 *   <li>The bulkhead is outside: a request holds its place during all its attempts, so at most that many threads can
 *       be waiting for this service.</li>
 * </ul>
 */
@Component
public class AirportsRoutesGuard {

    /** The service's name, also the group of its instances in the {@link HealthRegistry}. */
    public static final String SERVICE = "airports-routes-service";
    /** The Resilience4j instance name, and the "name" label of its metrics. */
    public static final String INSTANCE = "airports-routes";

    private final CircuitBreaker circuitBreaker;
    private final Retry retry;
    private final Bulkhead bulkhead;
    private final HealthRegistry health;
    private volatile Instant openedAt = Instant.EPOCH;

    public AirportsRoutesGuard(CircuitBreakerRegistry circuitBreakers, RetryRegistry retries,
                               BulkheadRegistry bulkheads, HealthRegistry health) {
        this.circuitBreaker = circuitBreakers.circuitBreaker(INSTANCE);
        this.retry = retries.retry(INSTANCE);
        this.bulkhead = bulkheads.bulkhead(INSTANCE);
        this.health = health;
        circuitBreaker.getEventPublisher().onStateTransition(event -> {
            if (event.getStateTransition().getToState() == CircuitBreaker.State.OPEN) {
                openedAt = Instant.now();
            }
        });
    }

    /**
     * @param request one request to one instance
     * @throws ServiceUnavailableException if it was not even tried (circuit open, or too many calls already waiting)
     */
    public <T> T call(Supplier<T> request) {
        try {
            return Bulkhead.decorateSupplier(bulkhead,
                    Retry.decorateSupplier(retry, CircuitBreaker.decorateSupplier(circuitBreaker, request))).get();
        } catch (CallNotPermittedException e) {
            throw new ServiceUnavailableException(SERVICE + " is unavailable (circuit breaker open). Try again later.", e);
        } catch (BulkheadFullException e) {
            throw new ServiceUnavailableException("Too many calls are waiting for " + SERVICE + ". Try again later.", e);
        }
    }

    /**
     * The circuit stays OPEN until a call is allowed to try again (after 10 s), so that "open for more than 1 minute"
     * can be seen by the alert. Without calls it would stay open for ever: once the health checks pass again, this
     * lets the next calls through.
     */
    @Scheduled(fixedDelayString = "${sidis.resilience.health-check-interval-ms:3000}")
    public void allowCallsOnceHealthy() {
        Duration wait = Duration.ofMillis(
                circuitBreaker.getCircuitBreakerConfig().getWaitIntervalFunctionInOpenState().apply(1));
        if (circuitBreaker.getState() == CircuitBreaker.State.OPEN && Instant.now().isAfter(openedAt.plus(wait))
                && instances().stream().anyMatch(EndpointHealth.Snapshot::healthy)) {
            circuitBreaker.transitionToHalfOpenState();
        }
    }

    /**
     * True while the service does not answer: the circuit is open, or no instance passes its health checks. The health
     * checks are needed because calls are rare (the local copies answer), so the breaker alone would notice late.
     */
    public boolean unavailable() {
        CircuitBreaker.State state = circuitBreaker.getState();
        if (state == CircuitBreaker.State.OPEN || state == CircuitBreaker.State.FORCED_OPEN) {
            return true;
        }
        List<EndpointHealth.Snapshot> instances = instances();
        return !instances.isEmpty() && instances.stream().noneMatch(EndpointHealth.Snapshot::healthy);
    }

    /** When any instance of the service last answered. */
    public Optional<Instant> lastAnswer() {
        return instances().stream().map(EndpointHealth.Snapshot::lastSuccess).filter(Objects::nonNull)
                .max(Instant::compareTo);
    }

    private List<EndpointHealth.Snapshot> instances() {
        return health.snapshot().stream().filter(s -> SERVICE.equals(s.group())).toList();
    }
}
