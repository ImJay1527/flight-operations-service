package pt.isep.sidis.flightops.api;

import org.springframework.core.MethodParameter;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;
import pt.isep.sidis.flightops.resilience.AirportsRoutesGuard;

/**
 * Graceful degradation (Assignment 3, WP3): while Airports &amp; Routes is unavailable the queries are still answered,
 * from the last known data, and say so:
 * <ul>
 *   <li>{@code X-Data-Stale: airports-routes-service} - the source whose latest changes may be missing;</li>
 *   <li>{@code X-Data-Stale-Since} - when that service last answered.</li>
 * </ul>
 * Commands are the opposite: a new SFO saga is refused with 503.
 */
@RestControllerAdvice(basePackageClasses = StaleDataHeaders.class)   // this package and api.v3
public class StaleDataHeaders implements ResponseBodyAdvice<Object> {

    public static final String STALE = "X-Data-Stale";
    public static final String SINCE = "X-Data-Stale-Since";

    private final AirportsRoutesGuard airportsRoutes;

    public StaleDataHeaders(AirportsRoutesGuard airportsRoutes) {
        this.airportsRoutes = airportsRoutes;
    }

    @Override
    public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
        return true;
    }

    @Override
    public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType contentType,
                                  Class<? extends HttpMessageConverter<?>> converterType,
                                  ServerHttpRequest request, ServerHttpResponse response) {
        String path = request.getURI().getPath();
        boolean flightData = path.startsWith("/api/") && !path.startsWith("/api/v3/sagas");   // not /internal/**
        if (flightData && HttpMethod.GET.equals(request.getMethod()) && airportsRoutes.unavailable()) {
            response.getHeaders().set(STALE, AirportsRoutesGuard.SERVICE);
            airportsRoutes.lastAnswer().ifPresent(at -> response.getHeaders().set(SINCE, at.toString()));
        }
        return body;
    }
}
