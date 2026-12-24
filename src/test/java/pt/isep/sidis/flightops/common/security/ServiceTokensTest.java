package pt.isep.sidis.flightops.common.security;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** Client Credentials: one token for many calls, renewed in time, and what happens while Keycloak is down. */
class ServiceTokensTest {

    private static final String TOKEN_URI = "http://keycloak/token";

    private final MovingClock clock = new MovingClock();
    private MockRestServiceServer keycloak;
    private ServiceTokens tokens;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl(TOKEN_URI);
        keycloak = MockRestServiceServer.bindTo(builder).build();
        tokens = new ServiceTokens(true, "flight-operations-service", "its-secret", null, builder.build(), clock);
    }

    @Test
    void asksKeycloakOnceAndReusesTheToken() {
        keycloak.expect(requestTo(TOKEN_URI)).andExpect(content().formDataContains(Map.of(
                        "grant_type", "client_credentials", "client_id", "flight-operations-service",
                        "client_secret", "its-secret")))
                .andRespond(token("first"));

        assertThat(tokens.bearer()).isEqualTo("Bearer first");
        clock.advance(Duration.ofSeconds(200));
        assertThat(tokens.bearer()).isEqualTo("Bearer first");
        keycloak.verify();
    }

    @Test
    void renewsItAMinuteBeforeItExpires() {
        keycloak.expect(requestTo(TOKEN_URI)).andRespond(token("first"));
        keycloak.expect(requestTo(TOKEN_URI)).andRespond(token("second"));

        tokens.bearer();
        clock.advance(Duration.ofSeconds(241));
        assertThat(tokens.bearer()).isEqualTo("Bearer second");
    }

    @Test
    void keepsTheCurrentTokenWhileKeycloakIsDownAndItIsStillValid() {
        keycloak.expect(requestTo(TOKEN_URI)).andRespond(token("first"));
        keycloak.expect(requestTo(TOKEN_URI)).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        tokens.bearer();
        clock.advance(Duration.ofSeconds(250));
        assertThat(tokens.bearer()).isEqualTo("Bearer first");
        assertThat(tokens.bearer()).as("Keycloak is not asked again at once").isEqualTo("Bearer first");
        keycloak.verify();
    }

    @Test
    void withoutAValidTokenItFailsAtOnceAndAsksAgainAfterTwoSeconds() {
        keycloak.expect(requestTo(TOKEN_URI)).andRespond(withStatus(HttpStatus.UNAUTHORIZED));
        keycloak.expect(requestTo(TOKEN_URI)).andRespond(token("after"));

        assertThatThrownBy(tokens::bearer).isInstanceOf(NoServiceTokenException.class);
        assertThatThrownBy(tokens::bearer).isInstanceOf(NoServiceTokenException.class);
        clock.advance(Duration.ofSeconds(2));
        assertThat(tokens.bearer()).isEqualTo("Bearer after");
    }

    private static org.springframework.test.web.client.ResponseCreator token(String value) {
        return withSuccess("{\"access_token\":\"" + value + "\",\"expires_in\":300}", MediaType.APPLICATION_JSON);
    }

    private static class MovingClock extends Clock {
        private Instant now = Instant.parse("2026-12-24T10:00:00Z");

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
