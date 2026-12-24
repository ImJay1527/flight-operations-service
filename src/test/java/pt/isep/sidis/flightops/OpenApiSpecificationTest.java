package pt.isep.sidis.flightops;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/** Writes docs/openapi.json from the code. The pipeline fails if the committed file is not the one written here. */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:openapi")
@AutoConfigureMockMvc
@ActiveProfiles("stub")
class OpenApiSpecificationTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @Test
    void theSpecificationOfTheExternalApiIsInTheRepository() throws Exception {
        JsonNode specification = json.readTree(mvc.perform(get("/v3/api-docs")).andReturn().getResponse().getContentAsByteArray());

        assertThat(specification.get("openapi").asText()).startsWith("3.");
        assertThat(specification.get("paths").has("/api/v3/flight-operations")).isTrue();
        assertThat(specification.get("paths").fieldNames()).toIterable().noneMatch(path -> path.startsWith("/internal"));
        Files.writeString(Path.of("docs", "openapi.json"), json.writerWithDefaultPrettyPrinter()
                .writeValueAsString(specification).replace("\r\n", "\n") + "\n");
    }
}
