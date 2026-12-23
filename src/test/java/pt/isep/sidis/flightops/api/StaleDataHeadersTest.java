package pt.isep.sidis.flightops.api;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import pt.isep.sidis.flightops.resilience.AirportsRoutesGuard;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StaleDataHeadersTest {

    private final AirportsRoutesGuard airportsRoutes = mock(AirportsRoutesGuard.class);

    private HttpHeaders headersOf(String method) {
        ServletServerHttpResponse response = new ServletServerHttpResponse(new MockHttpServletResponse());
        Object body = new StaleDataHeaders(airportsRoutes).beforeBodyWrite("body", null, null, null,
                new ServletServerHttpRequest(new MockHttpServletRequest(method, "/api/scheduled-flights/1")), response);
        assertThat(body).isEqualTo("body");
        return response.getHeaders();
    }

    @Test
    void aQueryIsMarkedAsStaleWhileAirportsAndRoutesIsUnavailable() {
        when(airportsRoutes.unavailable()).thenReturn(true);
        when(airportsRoutes.lastAnswer()).thenReturn(Optional.of(Instant.parse("2026-12-23T10:00:00Z")));

        HttpHeaders headers = headersOf("GET");

        assertThat(headers.getFirst(StaleDataHeaders.STALE)).isEqualTo("airports-routes-service");
        assertThat(headers.getFirst(StaleDataHeaders.SINCE)).isEqualTo("2026-12-23T10:00:00Z");
    }

    @Test
    void otherwiseThereIsNoMark() {
        assertThat(headersOf("GET")).doesNotContainKey(StaleDataHeaders.STALE);
        when(airportsRoutes.unavailable()).thenReturn(true);
        assertThat(headersOf("POST")).doesNotContainKey(StaleDataHeaders.STALE);
    }
}
