package pt.isep.sidis.flightops;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import pt.isep.sidis.flightops.common.security.JwtUtils;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** One standalone instance: the access rules. */
@SpringBootTest
@AutoConfigureMockMvc
class SecurityIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired JwtUtils jwtUtils;

    @Test
    void loginReturnsToken() throws Exception {
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"atcc\",\"password\":\"" + TestSecrets.demoUserPassword() + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").isNotEmpty());
    }

    @Test
    void loginWithWrongPasswordIs401() throws Exception {
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"atcc\",\"password\":\"wrong\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void publicApiWithoutTokenIs401() throws Exception {
        mvc.perform(get("/api/aircraft-utilization")).andExpect(status().isUnauthorized());
    }

    @Test
    void userTokenCannotCallInternalEndpoints() throws Exception {
        String userToken = jwtUtils.generateToken("atcc", "ATCC");
        mvc.perform(get("/internal/flights/active").header("Authorization", "Bearer " + userToken))
                .andExpect(status().isForbidden());
    }

    @Test
    void serviceTokenCanCallInternalEndpoints() throws Exception {
        String serviceToken = jwtUtils.generateServiceToken("flight-operations-service");
        mvc.perform(get("/internal/flights/active").header("Authorization", "Bearer " + serviceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(10));
    }

    @Test
    void serviceTokenCannotCallUserEndpoints() throws Exception {
        String serviceToken = jwtUtils.generateServiceToken("flight-operations-service");
        mvc.perform(get("/api/aircraft-utilization").header("Authorization", "Bearer " + serviceToken))
                .andExpect(status().isForbidden());
    }

    @Test
    void utilizationWorksStandaloneForAtcc() throws Exception {
        String userToken = jwtUtils.generateToken("atcc", "ATCC");
        mvc.perform(get("/api/aircraft-utilization").header("Authorization", "Bearer " + userToken))
                .andExpect(status().isOk());
    }

    // Role-based access (P1 p.2): a valid user token is not enough, the endpoint's role is checked too
    // (the table in docs/security.md)

    @Test
    void backofficeOperatorCannotReadTheReports() throws Exception {
        String userToken = jwtUtils.generateToken("operator", "BACKOFFICE_OPERATOR");
        mvc.perform(get("/api/aircraft-utilization").header("Authorization", "Bearer " + userToken))
                .andExpect(status().isForbidden());
    }

    @Test
    void backofficeOperatorCannotCancelAFlight() throws Exception {
        String userToken = jwtUtils.generateToken("operator", "BACKOFFICE_OPERATOR");
        mvc.perform(patch("/api/scheduled-flights/any/cancel").header("Authorization", "Bearer " + userToken))
                .andExpect(status().isForbidden());
    }

    @Test
    void maintenanceStaffCannotReadTheDepartures() throws Exception {
        String userToken = jwtUtils.generateToken("technician", "MAINTENANCE_TECHNICIAN");
        mvc.perform(get("/api/scheduled-flights/departures/LIS").header("Authorization", "Bearer " + userToken))
                .andExpect(status().isForbidden());
    }

    @Test
    void corsPreflightFromAllowedFrontendIsAccepted() throws Exception {
        // PL2 p.9: a browser asks first (OPTIONS) whether a page from another origin may call the API
        mvc.perform(options("/api/aircraft-utilization")
                        .header("Origin", "http://localhost:5173")
                        .header("Access-Control-Request-Method", "GET")
                        .header("Access-Control-Request-Headers", "Authorization"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "http://localhost:5173"));
    }

    @Test
    void corsPreflightFromUnknownOriginIsRefused() throws Exception {
        mvc.perform(options("/api/aircraft-utilization")
                        .header("Origin", "http://evil.example")
                        .header("Access-Control-Request-Method", "GET"))
                .andExpect(status().isForbidden());
    }
}
