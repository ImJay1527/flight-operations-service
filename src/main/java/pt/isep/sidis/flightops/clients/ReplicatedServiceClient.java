package pt.isep.sidis.flightops.clients;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import pt.isep.sidis.flightops.common.exceptions.ResourceNotFoundException;
import pt.isep.sidis.flightops.common.exceptions.ServiceUnavailableException;
import pt.isep.sidis.flightops.common.security.JwtUtils;
import pt.isep.sidis.flightops.common.tracing.RequestIdPropagation;
import pt.isep.sidis.flightops.resilience.CircuitOpenException;
import pt.isep.sidis.flightops.resilience.EndpointHealth;
import pt.isep.sidis.flightops.resilience.HealthRegistry;
import pt.isep.sidis.flightops.resilience.ResilientCaller;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import pt.isep.sidis.flightops.common.http.HttpClientFactory;

/**
 * Calls another service that runs as several instances: round-robin over the instances whose circuit isn't open,
 * the next one if an instance fails ({@link ResilientCaller}). A 404 is final: that instance already asked its own
 * peers. If no instance can be reached the answer is 404 too (as in PL3 p.11), saying the service couldn't be reached.
 */
public abstract class ReplicatedServiceClient {

    private static final Logger log = LoggerFactory.getLogger(ReplicatedServiceClient.class);

    public static final String CALLER_NAME = "flight-operations-service";

    private final List<Instance> instances = new ArrayList<>();
    private final JwtUtils jwtUtils;
    private final ResilientCaller caller;
    private final String targetName;
    private final AtomicInteger next = new AtomicInteger();

    private record Instance(EndpointHealth health, RestClient client) {
    }

    protected ReplicatedServiceClient(String targetName, List<String> baseUrls, JwtUtils jwtUtils,
                                      RestClient.Builder builder, HttpClientFactory httpClientFactory, Duration timeout,
                                      HealthRegistry registry, ResilientCaller caller) {
        this.targetName = targetName;
        this.jwtUtils = jwtUtils;
        this.caller = caller;
        ClientHttpRequestFactory factory = httpClientFactory.create(timeout);
        for (String url : baseUrls) {
            instances.add(new Instance(registry.register(targetName, url),
                    builder.clone().baseUrl(url).requestFactory(factory)
                            .requestInterceptor(RequestIdPropagation.INSTANCE).build()));
        }
    }

    protected <T> T get(String path, Class<T> type, String notFoundMessage, Object... uriVariables) {
        if (instances.isEmpty()) {
            throw new ServiceUnavailableException(targetName + " is not configured.");
        }
        int start = Math.floorMod(next.getAndIncrement(), instances.size());
        for (int i = 0; i < instances.size(); i++) {
            Instance instance = instances.get((start + i) % instances.size());
            try {
                return caller.call(instance.health(), true, () -> instance.client().get().uri(path, uriVariables)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtUtils.generateServiceToken(CALLER_NAME))
                        .retrieve()
                        .body(type));
            } catch (HttpClientErrorException.NotFound e) {
                throw new ResourceNotFoundException(notFoundMessage);
            } catch (HttpClientErrorException e) {
                // a configuration/contract problem: another instance won't fix it
                throw new ServiceUnavailableException(targetName + " rejected the request (" + e.getStatusCode() + ").", e);
            } catch (HttpServerErrorException.NotImplemented e) {
                // the other service doesn't have this endpoint yet
                throw new ServiceUnavailableException(targetName + " does not implement GET " + path + " yet (501).", e);
            } catch (CircuitOpenException e) {
                log.debug("{} instance {} skipped for {}: circuit open", targetName, instance.health().url(), path);
            } catch (RestClientException e) {
                log.warn("{} instance {} failed for {}: {}", targetName, instance.health().url(), path, e.getMessage());
            }
        }
        // nobody answered: we don't know whether it exists, so 503 (a 404 only comes from the service itself)
        throw new ServiceUnavailableException(targetName + " could not be reached (" + instances.size()
                + " instance(s) tried). Try again later.");
    }

    /**
     * One request to one instance, with the errors as they come: the caller adds the retry and the circuit breaker.
     * Round-robin over the instances that look healthy; if none does, one of them is asked anyway, so that it is the
     * caller's circuit breaker that decides when to stop.
     */
    protected <T> T getOnce(String path, Class<T> type, Object... uriVariables) {
        if (instances.isEmpty()) {
            throw new ServiceUnavailableException(targetName + " is not configured.");
        }
        int start = Math.floorMod(next.getAndIncrement(), instances.size());
        Instance chosen = instances.get(start);
        for (int i = 0; i < instances.size(); i++) {
            Instance candidate = instances.get((start + i) % instances.size());
            if (candidate.health().snapshot().healthy()) {
                chosen = candidate;
                break;
            }
        }
        RestClient client = chosen.client();
        return caller.once(chosen.health(), () -> client.get().uri(path, uriVariables)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtUtils.generateServiceToken(CALLER_NAME))
                .retrieve()
                .body(type));
    }
}
