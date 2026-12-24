package pt.isep.sidis.flightops.api;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** What the generated OpenAPI specification says besides the endpoints (docs/openapi.json, /swagger-ui.html). */
@Configuration
public class OpenApiConfig {

    @Bean
    OpenAPI flightOperationsApi() {
        return new OpenAPI()
                .info(new Info().title("AISafe Flight Operations API").version("3.0").description(
                        "Version 3 (/api/v3) schedules a flight through the SFO saga. Version 2 (/api/scheduled-flights) is "
                                + "deprecated: its answers carry the Deprecation and Sunset headers."))
                .components(new Components().addSecuritySchemes("accessToken",
                        new SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("bearer").bearerFormat("JWT")))
                .addSecurityItem(new SecurityRequirement().addList("accessToken"));
    }

    @Bean
    OpenApiCustomizer version2IsDeprecated() {
        return api -> api.getPaths().forEach((path, item) -> {
            if (path.startsWith(DeprecatedApiFilter.V2)) {
                item.readOperations().forEach(operation -> operation.setDeprecated(true));
            }
        });
    }
}
