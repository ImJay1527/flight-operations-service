package pt.isep.sidis.flightops.clients;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import pt.isep.sidis.flightops.common.exceptions.ResourceNotFoundException;
import pt.isep.sidis.flightops.common.exceptions.ServiceUnavailableException;
import pt.isep.sidis.flightops.common.security.ServiceTokens;
import pt.isep.sidis.flightops.resilience.AirportsRoutesGuard;
import pt.isep.sidis.flightops.resilience.HealthRegistry;
import pt.isep.sidis.flightops.resilience.ResilientCaller;

import java.time.Duration;
import java.util.List;
import pt.isep.sidis.flightops.common.http.HttpClientFactory;

/**
 * REST calls to the Airports &amp; Routes service. Every attempt goes to one instance; the retry (the next attempt is
 * another instance), the circuit breaker and the bulkhead are the {@link AirportsRoutesGuard}'s.
 */
@Component
@Qualifier(RouteDirectory.REMOTE)
@Profile("!stub")   // replaced by built-in data in the "stub" profile
public class AirportsRoutesClient extends ReplicatedServiceClient implements RouteDirectory {

    private final AirportsRoutesGuard guard;

    public AirportsRoutesClient(@Value("${flightops.services.airports-routes.urls:}") List<String> urls,
                                @Value("${flightops.services.airports-routes.timeout-ms:800}") long timeoutMs,
                                ServiceTokens tokens, RestClient.Builder builder, HttpClientFactory httpClientFactory,
                          HealthRegistry registry, ResilientCaller caller, AirportsRoutesGuard guard) {
        super(AirportsRoutesGuard.SERVICE, urls.stream().filter(u -> !u.isBlank()).toList(),
                tokens, builder, httpClientFactory, Duration.ofMillis(timeoutMs), registry, caller);
        this.guard = guard;
    }

    @Override
    public RouteInfo getRoute(String routeId) {
        return guarded("/internal/routes/{routeId}", RouteInfo.class,
                "Flight Route not found with ID: " + routeId, routeId);
    }

    @Override
    public AirportInfo getAirport(String iataCode) {
        return guarded("/internal/airports/{iata}", AirportInfo.class,
                "Airport not found with IATA code: " + iataCode, iataCode);
    }

    private <T> T guarded(String path, Class<T> type, String notFoundMessage, Object... uriVariables) {
        String service = AirportsRoutesGuard.SERVICE;
        try {
            return guard.call(() -> getOnce(path, type, uriVariables));
        } catch (HttpClientErrorException.NotFound e) {
            throw new ResourceNotFoundException(notFoundMessage);
        } catch (HttpClientErrorException e) {
            throw new ServiceUnavailableException(service + " rejected the request (" + e.getStatusCode() + ").", e);
        } catch (HttpServerErrorException.NotImplemented e) {
            throw new ServiceUnavailableException(service + " does not implement GET " + path + " yet (501).", e);
        } catch (RestClientException e) {
            throw new ServiceUnavailableException(service + " could not be reached. Try again later.", e);
        }
    }
}
