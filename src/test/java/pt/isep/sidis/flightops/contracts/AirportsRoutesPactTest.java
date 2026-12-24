package pt.isep.sidis.flightops.contracts;

import au.com.dius.pact.consumer.MockServer;
import au.com.dius.pact.consumer.dsl.LambdaDsl;
import au.com.dius.pact.consumer.dsl.PactDslJsonRootValue;
import au.com.dius.pact.consumer.dsl.PactDslWithProvider;
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt;
import au.com.dius.pact.consumer.junit5.PactTestFor;
import au.com.dius.pact.core.model.PactSpecVersion;
import au.com.dius.pact.core.model.RequestResponsePact;
import au.com.dius.pact.core.model.annotations.Pact;
import au.com.dius.pact.core.model.annotations.PactDirectory;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.web.client.RestClient;
import pt.isep.sidis.flightops.clients.AirportInfo;
import pt.isep.sidis.flightops.clients.AirportsRoutesClient;
import pt.isep.sidis.flightops.clients.RouteInfo;
import pt.isep.sidis.flightops.common.exceptions.ResourceNotFoundException;
import pt.isep.sidis.flightops.common.http.HttpClientFactory;
import pt.isep.sidis.flightops.common.metrics.FlightOpsMetrics;
import pt.isep.sidis.flightops.common.security.JwtUtils;
import pt.isep.sidis.flightops.resilience.AirportsRoutesGuard;
import pt.isep.sidis.flightops.resilience.HealthRegistry;
import pt.isep.sidis.flightops.resilience.ResilientCaller;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * Consumer-driven contract (Pact): the HTTP calls from Flight Operations to Airports &amp; Routes. The real client runs
 * against Pact's mock server, which writes {@code pacts/flight-operations-service-airports-routes-service.json}; that
 * service verifies the file in its own build (pacts/README.md). Only what this service uses is in the contract.
 */
@ExtendWith(PactConsumerTestExt.class)
@PactTestFor(providerName = "airports-routes-service", pactVersion = PactSpecVersion.V3)
@PactDirectory("pacts")
class AirportsRoutesPactTest {

    private static final String CONSUMER = "flight-operations-service";
    private static final Map<String, String> JSON = Map.of("Content-Type", "application/json");

    /** The client as the application builds it, with one instance: the mock server. */
    private static AirportsRoutesClient client(MockServer server) {
        JwtUtils jwt = mock(JwtUtils.class);
        when(jwt.generateServiceToken(any())).thenReturn("service-token");
        FlightOpsMetrics metrics = new FlightOpsMetrics(new SimpleMeterRegistry());
        HealthRegistry health = new HealthRegistry(3, 10_000, 60_000, metrics);
        AirportsRoutesGuard guard = new AirportsRoutesGuard(CircuitBreakerRegistry.ofDefaults(),
                RetryRegistry.ofDefaults(), BulkheadRegistry.ofDefaults(), health);
        return new AirportsRoutesClient(List.of(server.getUrl()), 5_000, jwt, RestClient.builder(),
                new HttpClientFactory(new DefaultSslBundleRegistry(), "", 10), health, new ResilientCaller(3, 1, 2.0, metrics), guard);
    }

    @Pact(consumer = CONSUMER)
    RequestResponsePact activeRoute(PactDslWithProvider pact) {
        return pact.given("route route-opo-lis exists and is active")
                .uponReceiving("a request for an active route")
                .path("/internal/routes/route-opo-lis").method("GET")
                .matchHeader("Authorization", "Bearer .+", "Bearer service-token")
                .willRespondWith().status(200).headers(JSON)
                .body(LambdaDsl.newJsonBody(route -> {
                    route.stringValue("routeId", "route-opo-lis");
                    route.stringValue("status", "ACTIVE");
                    route.numberType("distanceKm", 277.0);
                    route.numberType("minRangeRequired", 350.0);
                    route.integerType("minCapacityRequired", 100);
                    for (String end : List.of("origin", "destination")) {
                        route.object(end, airport -> {
                            airport.stringValue("iataCode", "origin".equals(end) ? "OPO" : "LIS");
                            airport.stringMatcher("status", "OPERATIONAL|CLOSED|UNDER_MAINTENANCE", "OPERATIONAL");
                            airport.minArrayLike("certifiedModels", 1,
                                    PactDslJsonRootValue.stringType("A320neo"), 1);
                        });
                    }
                }).build())
                .toPact();
    }

    @Test
    @PactTestFor(pactMethod = "activeRoute")
    void anActiveRouteHasWhatABookingNeeds(MockServer server) {
        RouteInfo route = client(server).getRoute("route-opo-lis");

        assertThat(route.isActive()).isTrue();
        assertThat(route.distanceKm()).isEqualTo(277.0);
        assertThat(route.minRangeRequired()).isEqualTo(350.0);
        assertThat(route.minCapacityRequired()).isEqualTo(100);
        assertThat(route.origin().iataCode()).isEqualTo("OPO");
        assertThat(route.destination().isOperational()).isTrue();
        assertThat(route.destination().isCertifiedFor("A320neo")).isTrue();
    }

    @Pact(consumer = CONSUMER)
    RequestResponsePact unknownRoute(PactDslWithProvider pact) {
        return pact.given("route route-unknown does not exist")
                .uponReceiving("a request for a route that does not exist")
                .path("/internal/routes/route-unknown").method("GET")
                .matchHeader("Authorization", "Bearer .+", "Bearer service-token")
                .willRespondWith().status(404)
                .toPact();
    }

    @Test
    @PactTestFor(pactMethod = "unknownRoute")
    void anUnknownRouteIsNotFound(MockServer server) {
        assertThatThrownBy(() -> client(server).getRoute("route-unknown")).isInstanceOf(ResourceNotFoundException.class);
    }

    @Pact(consumer = CONSUMER)
    RequestResponsePact airport(PactDslWithProvider pact) {
        return pact.given("airport LIS exists")
                .uponReceiving("a request for an airport")
                .path("/internal/airports/LIS").method("GET")
                .matchHeader("Authorization", "Bearer .+", "Bearer service-token")
                .willRespondWith().status(200).headers(JSON)
                .body(LambdaDsl.newJsonBody(airport -> {
                    airport.stringValue("iataCode", "LIS");
                    airport.stringMatcher("status", "OPERATIONAL|CLOSED|UNDER_MAINTENANCE", "OPERATIONAL");
                    airport.minArrayLike("certifiedModels", 1,
                            PactDslJsonRootValue.stringType("A320neo"), 1);
                }).build())
                .toPact();
    }

    @Test
    @PactTestFor(pactMethod = "airport")
    void anAirportHasItsStatusAndCertifiedModels(MockServer server) {
        AirportInfo lisbon = client(server).getAirport("LIS");

        assertThat(lisbon.isOperational()).isTrue();
        assertThat(lisbon.isCertifiedFor("A320neo")).isTrue();
    }
}
