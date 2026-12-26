package pt.isep.sidis.flightops;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import pt.isep.sidis.flightops.common.security.ServiceTokens;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Profile oauth2 (Assignment 3, WP4) with a stand-in for Keycloak: its key set and its token endpoint. The tokens are
 * signed and checked for real: signature, issuer, audience, expiration, and then the role of each endpoint.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("oauth2")
class KeycloakSecurityTest {

    private static final String ISSUER = "https://keycloak:8443/realms/aisafe";
    private static final String REPORT = "/api/aircraft-utilization";
    private static final RSAKey KEY = newKey();
    private static final HttpServer KEYCLOAK = startKeycloak();

    @Autowired MockMvc mvc;
    @Autowired ServiceTokens serviceTokens;

    @DynamicPropertySource
    static void keycloak(DynamicPropertyRegistry registry) {
        String url = "http://localhost:" + KEYCLOAK.getAddress().getPort();
        registry.add("sidis.oauth2.issuer-uri", () -> ISSUER);
        registry.add("sidis.oauth2.jwk-set-uri", () -> url + "/certs");
        registry.add("sidis.oauth2.token-uri", () -> url + "/token");
        registry.add("sidis.oauth2.client-secret", () -> "secret");
    }

    @AfterAll
    static void stop() {
        KEYCLOAK.stop(0);
    }

    @Test
    void acceptsAValidToken() throws Exception {
        call(get(REPORT), token("FLIGHT_PLANNER")).andExpect(status().isOk());
    }

    @Test
    void refusesATokenOfAnotherIssuer() throws Exception {
        call(get(REPORT), token(KEY, c -> c.issuer("http://other/realms/aisafe"), "ADMIN")).andExpect(status().isUnauthorized());
    }

    @Test
    void refusesATokenForAnotherAudience() throws Exception {
        call(get(REPORT), token(KEY, c -> c.audience("account"), "ADMIN")).andExpect(status().isUnauthorized());
    }

    @Test
    void refusesAnExpiredToken() throws Exception {
        call(get(REPORT), token(KEY, c -> c.expirationTime(Date.from(Instant.now().minusSeconds(120))), "ADMIN"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void refusesATokenSignedWithAnotherKey() throws Exception {
        RSAKey forged = new RSAKeyGenerator(2048).keyID(KEY.getKeyID()).generate();
        call(get(REPORT), token(forged, c -> { }, "ADMIN")).andExpect(status().isUnauthorized());
    }

    @Test
    void refusesTheSharedSecretTokensOfAssignment2() throws Exception {
        SignedJWT old = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), new JWTClaimsSet.Builder().subject("atcc")
                .claim("role", "ATCC").expirationTime(Date.from(Instant.now().plusSeconds(60))).build());
        old.sign(new MACSigner(System.getProperty("JWT_SECRET").getBytes(StandardCharsets.UTF_8)));
        call(get(REPORT), old.serialize()).andExpect(status().isUnauthorized());
    }

    @Test
    void thereIsNoLocalSignIn() throws Exception {
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"atcc\",\"password\":\"any\"}")).andExpect(status().isNotFound());
    }

    @Test
    void theAuditorReadsButChangesNothing() throws Exception {
        String auditor = token("AUDITOR");
        call(get(REPORT), auditor).andExpect(status().isOk());
        call(get("/api/cluster/health"), auditor).andExpect(status().isOk());
        call(patch("/api/scheduled-flights/any/cancel"), auditor).andExpect(status().isForbidden());
        call(patch("/api/v3/flight-operations/any/cancel"), auditor).andExpect(status().isForbidden());
        call(get("/api/v3/admin/dead-letters/flight.events.dlq"), auditor).andExpect(status().isForbidden());
    }

    @Test
    void theMaintenanceEngineerHasNoAccessToFlights() throws Exception {
        call(get(REPORT), token("MAINTENANCE_ENGINEER")).andExpect(status().isForbidden());
    }

    @Test
    void onlyServicesCallInternalEndpoints() throws Exception {
        call(get("/internal/flights/active"), token("SERVICE")).andExpect(status().isOk());
        call(get("/internal/flights/active"), token("ADMIN")).andExpect(status().isForbidden());
        call(get(REPORT), token("SERVICE")).andExpect(status().isForbidden());
    }

    @Test
    void thisServiceGetsItsOwnTokenFromKeycloak() throws Exception {
        String bearer = serviceTokens.bearer();
        assertThat(serviceTokens.bearer()).as("reused").isEqualTo(bearer);
        mvc.perform(get("/internal/flights/active").header("Authorization", bearer)).andExpect(status().isOk());
    }

    private org.springframework.test.web.servlet.ResultActions call(MockHttpServletRequestBuilder request, String token)
            throws Exception {
        return mvc.perform(request.header("Authorization", "Bearer " + token));
    }

    private static String token(String... roles) {
        return token(KEY, c -> { }, roles);
    }

    private static String token(RSAKey key, Consumer<JWTClaimsSet.Builder> change, String... roles) {
        JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder().subject("id-of-the-user").issuer(ISSUER)
                .audience(List.of("aisafe-services", "account"))
                .claim("preferred_username", "someone").claim("realm_access", Map.of("roles", List.of(roles)))
                .issueTime(new Date()).expirationTime(Date.from(Instant.now().plusSeconds(300)));
        change.accept(claims);
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims.build());
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static RSAKey newKey() {
        try {
            return new RSAKeyGenerator(2048).keyID("realm-key").generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static HttpServer startKeycloak() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            answer(server, "/certs", new JWKSet(KEY.toPublicJWK()).toString());
            answer(server, "/token", "{\"access_token\":\"" + token("SERVICE") + "\",\"expires_in\":300}");
            server.start();
            return server;
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static void answer(HttpServer server, String path, String json) {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        server.createContext(path, exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
    }
}
