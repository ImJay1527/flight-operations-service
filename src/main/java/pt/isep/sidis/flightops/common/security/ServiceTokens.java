package pt.isep.sidis.flightops.common.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import pt.isep.sidis.flightops.common.http.HttpClientFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

/**
 * The token this service sends when it calls another service or another of its instances. Profile "oauth2": from
 * Keycloak, with the Client Credentials grant. Without it: signed here with the shared secret ({@link JwtUtils}).
 *
 * <p>One token is used until a minute before it expires. If Keycloak does not answer then, the current token is used
 * for as long as it is valid; after that, calls fail at once and Keycloak is asked again every 2 seconds.
 */
@Component
public class ServiceTokens {

    private static final Logger log = LoggerFactory.getLogger(ServiceTokens.class);

    static final String SERVICE_NAME = "flight-operations-service";
    private static final Duration RENEW_BEFORE = Duration.ofMinutes(1);
    private static final Duration ASK_AGAIN_AFTER = Duration.ofSeconds(2);

    private final boolean oauth2;
    private final JwtUtils jwtUtils;
    private final RestClient keycloak;
    private final MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
    private final Clock clock;

    private String token;
    private Instant expiresAt = Instant.EPOCH;
    private Instant askAgainAt = Instant.EPOCH;

    @Autowired
    public ServiceTokens(@Value("${sidis.oauth2.enabled:false}") boolean oauth2,
                         @Value("${sidis.oauth2.token-uri:}") String tokenUri,
                         @Value("${sidis.oauth2.client-id:}") String clientId,
                         @Value("${sidis.oauth2.client-secret:}") String clientSecret,
                         ObjectProvider<JwtUtils> jwtUtils, HttpClientFactory httpClientFactory) {
        this(oauth2, clientId, clientSecret, jwtUtils.getIfAvailable(),
                RestClient.builder().baseUrl(tokenUri).requestFactory(httpClientFactory.create(Duration.ofSeconds(2))).build(),
                Clock.systemUTC());
    }

    ServiceTokens(boolean oauth2, String clientId, String clientSecret, JwtUtils jwtUtils, RestClient keycloak,
                  Clock clock) {
        this.oauth2 = oauth2;
        this.jwtUtils = jwtUtils;
        this.keycloak = keycloak;
        this.clock = clock;
        form.add("grant_type", "client_credentials");
        form.add("client_id", clientId);
        form.add("client_secret", clientSecret);
    }

    /**
     * Value of the Authorization header.
     *
     * @throws NoServiceTokenException if Keycloak has to be asked for a token and does not answer
     */
    public String bearer() {
        return "Bearer " + (oauth2 ? fromKeycloak() : jwtUtils.generateServiceToken(SERVICE_NAME));
    }

    private synchronized String fromKeycloak() {
        Instant now = clock.instant();
        boolean valid = now.isBefore(expiresAt);
        if (valid && now.isBefore(expiresAt.minus(RENEW_BEFORE))) {
            return token;
        }
        if (now.isBefore(askAgainAt)) {
            if (valid) {
                return token;
            }
            throw new NoServiceTokenException("No service token: Keycloak did not answer", null);
        }
        try {
            Map<?, ?> answer = keycloak.post().contentType(MediaType.APPLICATION_FORM_URLENCODED).body(form)
                    .retrieve().body(Map.class);
            if (answer == null || !(answer.get("access_token") instanceof String newToken)
                    || !(answer.get("expires_in") instanceof Number seconds)) {
                throw new RestClientException("Keycloak answered without an access_token");
            }
            token = newToken;
            expiresAt = now.plusSeconds(seconds.longValue());
            return token;
        } catch (RestClientException e) {
            askAgainAt = clock.instant().plus(ASK_AGAIN_AFTER);
            log.warn("Could not get a service token from Keycloak{}: {}", valid ? " (using the current one)" : "", e.getMessage());
            if (valid) {
                return token;
            }
            throw new NoServiceTokenException("No service token: " + e.getMessage(), e);
        }
    }
}
