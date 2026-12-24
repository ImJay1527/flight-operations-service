package pt.isep.sidis.flightops.resilience;

import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import pt.isep.sidis.flightops.common.exceptions.ServiceUnavailableException;
import pt.isep.sidis.flightops.common.metrics.FlightOpsMetrics;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The guard with the values of application.properties (read from there), except the waits between attempts. */
class AirportsRoutesGuardTest {

    private static final String URL = "http://airports-1:8082";

    private final Properties properties = new Properties();
    private final AtomicInteger requests = new AtomicInteger();
    private CircuitBreakerRegistry circuitBreakers;
    private HealthRegistry health;
    private Duration openFor = Duration.ofSeconds(10);

    @BeforeEach
    void loadProperties() throws IOException {
        try (InputStream in = getClass().getResourceAsStream("/application.properties")) {
            properties.load(in);
        }
        health = new HealthRegistry(3, 10_000, 60_000, new FlightOpsMetrics(new SimpleMeterRegistry()));
    }

    private int value(String key) {
        return Integer.parseInt(properties.getProperty(key));
    }

    private AirportsRoutesGuard guard(int attempts) {
        circuitBreakers = CircuitBreakerRegistry.of(CircuitBreakerConfig.custom()
                .failureRateThreshold(value("resilience4j.circuitbreaker.instances.airports-routes.failure-rate-threshold"))
                .slidingWindowSize(value("resilience4j.circuitbreaker.instances.airports-routes.sliding-window-size"))
                .minimumNumberOfCalls(value("resilience4j.circuitbreaker.instances.airports-routes.minimum-number-of-calls"))
                .automaticTransitionFromOpenToHalfOpenEnabled(Boolean.parseBoolean(properties.getProperty(
                        "resilience4j.circuitbreaker.instances.airports-routes.automatic-transition-from-open-to-half-open-enabled")))
                .permittedNumberOfCallsInHalfOpenState(value("resilience4j.circuitbreaker.instances.airports-routes.permitted-number-of-calls-in-half-open-state"))
                .waitDurationInOpenState(openFor)
                .recordExceptions(ResourceAccessException.class).build());
        RetryRegistry retries = RetryRegistry.of(RetryConfig.custom().maxAttempts(attempts)
                .waitDuration(Duration.ofMillis(1)).retryExceptions(ResourceAccessException.class).build());
        return new AirportsRoutesGuard(circuitBreakers, retries, BulkheadRegistry.of(BulkheadConfig.ofDefaults()), health);
    }

    private Supplier<String> down() {
        return () -> {
            requests.incrementAndGet();
            throw new ResourceAccessException("connection refused");
        };
    }

    private void failTimes(AirportsRoutesGuard guard, int times) {
        for (int i = 0; i < times; i++) {
            assertThatThrownBy(() -> guard.call(down())).isInstanceOf(ResourceAccessException.class);
        }
    }

    @Test
    void theConfigurationHasTheValuesOfGroup8() {
        int g = 8;
        assertThat(value("resilience4j.retry.instances.airports-routes.max-attempts")).isEqualTo(2 + g % 3).isEqualTo(4);
        assertThat(value("resilience4j.circuitbreaker.instances.airports-routes.failure-rate-threshold"))
                .isEqualTo(40 + 5 * (g % 5)).isEqualTo(55);
        assertThat(value("resilience4j.circuitbreaker.instances.airports-routes.sliding-window-size"))
                .isEqualTo(10 + g).isEqualTo(18);
        assertThat(value("flightops.services.airports-routes.timeout-ms")).isEqualTo(800 + 50 * (g % 4)).isEqualTo(800);
    }

    @Test
    void aCallIsTriedFourTimesInAll() {
        failTimes(guard(value("resilience4j.retry.instances.airports-routes.max-attempts")), 1);

        assertThat(requests).hasValue(4);
    }

    @Test
    void tenFailuresInEighteenCallsOpenTheCircuitAndTheNextCallIsNotMade() {
        AirportsRoutesGuard guard = guard(1);
        for (int i = 0; i < 8; i++) {
            guard.call(() -> "ok");
        }
        failTimes(guard, 10);   // 10 of 18 = 55.6%

        assertThat(guard.unavailable()).isTrue();
        assertThatThrownBy(() -> guard.call(down())).isInstanceOf(ServiceUnavailableException.class)
                .hasMessageContaining("circuit breaker open");
        assertThat(requests).hasValue(10);
    }

    @Test
    void nineFailuresInEighteenCallsDoNot() {
        AirportsRoutesGuard guard = guard(1);
        for (int i = 0; i < 9; i++) {
            guard.call(() -> "ok");
        }
        failTimes(guard, 9);   // 9 of 18 = 50%

        assertThat(circuitBreakers.circuitBreaker(AirportsRoutesGuard.INSTANCE).getState())
                .isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(guard.unavailable()).isFalse();
    }

    @Test
    void theCircuitStaysOpenUntilTheServiceIsHealthyAgain() throws InterruptedException {
        openFor = Duration.ofMillis(50);
        AirportsRoutesGuard guard = guard(1);
        EndpointHealth instance = health.register(AirportsRoutesGuard.SERVICE, URL);
        for (int i = 0; i < 3; i++) {
            instance.recordFailure("down");
        }
        failTimes(guard, 18);
        CircuitBreaker circuit = circuitBreakers.circuitBreaker(AirportsRoutesGuard.INSTANCE);
        Thread.sleep(100);

        guard.allowCallsOnceHealthy();
        assertThat(circuit.getState()).isEqualTo(CircuitBreaker.State.OPEN);   // the alert sees it open all the time

        instance.recordSuccess();
        guard.allowCallsOnceHealthy();
        assertThat(circuit.getState()).isEqualTo(CircuitBreaker.State.HALF_OPEN);
        assertThat(guard.unavailable()).isFalse();
        for (int i = 0; i < 3; i++) {
            guard.call(() -> "ok");
        }
        assertThat(circuit.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void aHealthyInstanceDoesNotShortenTheTimeTheCircuitIsOpen() {
        AirportsRoutesGuard guard = guard(1);
        health.register(AirportsRoutesGuard.SERVICE, URL).recordSuccess();
        failTimes(guard, 18);

        guard.allowCallsOnceHealthy();

        assertThat(circuitBreakers.circuitBreaker(AirportsRoutesGuard.INSTANCE).getState())
                .isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(guard.unavailable()).isTrue();
    }

    @Test
    void aNotFoundIsAnAnswerNotAFailure() {
        AirportsRoutesGuard guard = guard(4);
        for (int i = 0; i < 18; i++) {
            assertThatThrownBy(() -> guard.call(() -> {
                requests.incrementAndGet();
                throw HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", null, null, null);
            })).isInstanceOf(HttpClientErrorException.NotFound.class);
        }

        assertThat(requests).hasValue(18);   // never retried
        assertThat(guard.unavailable()).isFalse();
    }

    @Test
    void itIsUnavailableWhenNoInstancePassesItsHealthChecks() {
        AirportsRoutesGuard guard = guard(4);
        EndpointHealth one = health.register(AirportsRoutesGuard.SERVICE, URL);
        EndpointHealth two = health.register(AirportsRoutesGuard.SERVICE, "http://airports-2:8082");
        one.recordSuccess();
        for (int i = 0; i < 3; i++) {
            one.recordFailure("down");
        }
        assertThat(guard.unavailable()).isFalse();   // the other instance still answers
        for (int i = 0; i < 3; i++) {
            two.recordFailure("down");
        }

        assertThat(guard.unavailable()).isTrue();
        assertThat(guard.lastAnswer()).isPresent();

        two.recordSuccess();
        assertThat(guard.unavailable()).isFalse();
    }
}
