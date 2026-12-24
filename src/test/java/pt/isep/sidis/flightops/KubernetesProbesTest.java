package pt.isep.sidis.flightops;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Profile k8s with no broker running (Assignment 3, WP2; ADR 0020): what each probe answers. */
@SpringBootTest(properties = {
        "HOSTNAME=flightops-0",
        "CLUSTER_DISCOVERY=http://flightops-{i}.peers.invalid:8083", "CLUSTER_MAX_INSTANCES=1",
        "DB_URL=jdbc:h2:mem:probes;NON_KEYWORDS=VALUE", "DB_USER=sa", "DB_PASSWORD=",
        "RABBITMQ_HOST=localhost", "RABBITMQ_PORT=1"})
@AutoConfigureMockMvc
@ActiveProfiles("k8s")
class KubernetesProbesTest {

    @Autowired MockMvc mvc;

    @Test
    void notReadyWithoutTheBroker() throws Exception {
        mvc.perform(get("/actuator/health/readiness")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value("DOWN"));
    }

    @Test
    void aliveWithoutTheBroker() throws Exception {
        mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
    }

    @Test
    void theOtherInstancesStillUseIt() throws Exception {
        mvc.perform(get("/actuator/health/serving")).andExpect(status().isOk());
    }
}
