package pt.isep.sidis.flightops.common.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.web.client.RestTemplate;
import pt.isep.sidis.flightops.common.http.HttpClientFactory;

import java.time.Duration;
import java.util.List;

/**
 * Validates the Keycloak access tokens in this service, without asking Keycloak for each request: signature (RS256),
 * issuer, audience and expiration (Assignment 3, WP4; ADR 0019). Profile "oauth2".
 *
 * <p>Keycloak's public keys are kept once fetched and only fetched again for a key not seen before, so requests are
 * still accepted while Keycloak is down.
 */
@Configuration
@ConditionalOnProperty(name = "sidis.oauth2.enabled", havingValue = "true")
class OAuth2Config {

    @Bean
    JwtDecoder jwtDecoder(@Value("${sidis.oauth2.jwk-set-uri}") String jwkSetUri,
                          @Value("${sidis.oauth2.issuer-uri}") String issuer,
                          @Value("${sidis.oauth2.audience}") String audience,
                          HttpClientFactory httpClientFactory) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(jwkSetUri)
                .restOperations(new RestTemplate(httpClientFactory.create(Duration.ofSeconds(2))))
                .cache(new ConcurrentMapCache("keycloak-keys"))
                .build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(issuer),   // also checks exp and nbf
                new JwtClaimValidator<List<String>>("aud", aud -> aud != null && aud.contains(audience))));
        return decoder;
    }
}
