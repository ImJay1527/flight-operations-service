package pt.isep.sidis.flightops.common.tracing;

import io.micrometer.observation.ObservationPredicate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.observation.ClientRequestObservationContext;
import org.springframework.http.server.observation.ServerRequestObservationContext;

/**
 * The health checks between the instances and the Prometheus scrapes (every few seconds) are neither traced nor
 * counted as requests: they would hide the real ones in Jaeger and lower the latencies on the dashboard.
 */
@Configuration
public class ObservationConfig {

    @Bean
    ObservationPredicate noActuatorObservations() {
        return (name, context) -> {
            if (context instanceof ServerRequestObservationContext server && server.getCarrier() != null) {
                return !isActuator(server.getCarrier().getRequestURI());
            }
            if (context instanceof ClientRequestObservationContext client && client.getCarrier() != null) {
                return !isActuator(client.getCarrier().getURI().getPath());
            }
            return true;
        };
    }

    static boolean isActuator(String path) {
        return path != null && path.startsWith("/actuator");
    }
}
