package pt.isep.sidis.flightops.common.security;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.List;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    private static final AuthenticationEntryPoint UNAUTHORIZED =
            (request, response, e) -> response.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Unauthorized");

    private final ObjectProvider<AuthTokenFilter> authTokenFilter;
    private final ObjectProvider<JwtDecoder> keycloakTokens;
    private final ObjectProvider<InternalMtlsFilter> internalMtlsFilter;
    private final AuditLogFilter auditLogFilter;

    SecurityConfig(ObjectProvider<AuthTokenFilter> authTokenFilter, ObjectProvider<JwtDecoder> keycloakTokens,
                   ObjectProvider<InternalMtlsFilter> internalMtlsFilter, AuditLogFilter auditLogFilter) {
        this.authTokenFilter = authTokenFilter;
        this.keycloakTokens = keycloakTokens;
        this.internalMtlsFilter = internalMtlsFilter;
        this.auditLogFilter = auditLogFilter;
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http.csrf(csrf -> csrf.disable())
                .cors(cors -> { })   // corsConfigurationSource below
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(e -> e.authenticationEntryPoint(UNAUTHORIZED))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/auth/**").permitAll()
                        .requestMatchers("/actuator/health/**").permitAll()
                        // scraped by Prometheus inside the cluster, without a user; numbers only, no flight data
                        .requestMatchers("/actuator/prometheus").permitAll()
                        // only exposed in the "stub" (test) profile; even then only for ADMIN
                        .requestMatchers("/actuator/shutdown").hasRole("ADMIN")
                        .requestMatchers("/actuator/metrics/**").hasRole("ADMIN")
                        .requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll()
                        .requestMatchers("/error").permitAll()
                        // the dashboard page itself holds no data; it signs in and calls /api/cluster/overview
                        .requestMatchers("/dashboard", "/dashboard.html").permitAll()
                        // service-to-service only: never callable with a normal user token
                        .requestMatchers("/internal/**").hasRole(JwtUtils.SERVICE_ROLE)
                        .anyRequest().authenticated());

        internalMtlsFilter.ifAvailable(filter -> http.addFilterBefore(filter, UsernamePasswordAuthenticationFilter.class));
        JwtDecoder decoder = keycloakTokens.getIfAvailable();
        if (decoder != null) {
            // profile oauth2: only access tokens of Keycloak
            http.oauth2ResourceServer(server -> server.authenticationEntryPoint(UNAUTHORIZED)
                    .jwt(jwt -> jwt.decoder(decoder).jwtAuthenticationConverter(new KeycloakAuthenticationConverter())));
            http.addFilterAfter(auditLogFilter, BearerTokenAuthenticationFilter.class);
        } else {
            http.addFilterBefore(authTokenFilter.getObject(), UsernamePasswordAuthenticationFilter.class);
            http.addFilterAfter(auditLogFilter, AuthTokenFilter.class);
        }
        return http.build();
    }

    /**
     * CORS (PL2 p.9): lets a web frontend on another origin call /api/** from the browser. No cookies are used (the JWT
     * is in the Authorization header), so credentials stay off.
     */
    @Bean
    public CorsConfigurationSource corsConfigurationSource(
            @Value("${sidis.cors.allowed-origins:http://localhost:3000,http://localhost:5173}") List<String> allowedOrigins) {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOriginPatterns(allowedOrigins);
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of("Authorization", "Content-Type", "X-Request-Id", "X-Read-Side"));
        config.setExposedHeaders(List.of("X-Instance", "X-Version", "X-Request-Id", "X-Data-Source",
                "X-Partial-Result", "X-Unreachable-Peers", "X-Stored-On", "X-Replicas", "Location", "Retry-After",
                "X-Read-Side", "X-Read-Model", "X-Read-Model-Updated"));
        config.setMaxAge(3600L);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", config);   // not /internal/**: services don't use browsers
        return source;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
