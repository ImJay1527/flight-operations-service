package pt.isep.sidis.flightops.api;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

class DeprecatedApiFilterTest {

    private MockHttpServletResponse answerTo(String path) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        new DeprecatedApiFilter("2026-12-29", "2027-06-30")
                .doFilter(new MockHttpServletRequest("GET", path), response, new MockFilterChain());
        return response;
    }

    @Test
    void version2SaysItIsDeprecatedUntilWhenAndWhatReplacesIt() throws Exception {
        MockHttpServletResponse response = answerTo("/api/scheduled-flights/F-1");

        assertThat(response.getHeader("Deprecation")).isEqualTo("@1798502400");   // 2026-12-29T00:00:00Z
        assertThat(response.getHeader("Sunset")).isEqualTo("Wed, 30 Jun 2027 00:00:00 GMT");
        assertThat(response.getHeader("Link")).isEqualTo("</api/v3/flight-operations>; rel=\"successor-version\"");
    }

    @Test
    void version3AndTheReportsAreNotDeprecated() throws Exception {
        assertThat(answerTo("/api/v3/flight-operations/F-1").getHeader("Deprecation")).isNull();
        assertThat(answerTo("/api/fuel-efficiency/routes").getHeader("Deprecation")).isNull();
    }
}
