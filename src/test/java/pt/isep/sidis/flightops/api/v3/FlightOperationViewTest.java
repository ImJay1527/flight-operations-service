package pt.isep.sidis.flightops.api.v3;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;
import pt.isep.sidis.flightops.api.dto.FlightView;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/** Variant A0: departureTime is replaced by scheduledDeparture and estimatedDeparture, both with their UTC offset. */
class FlightOperationViewTest {

    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    @Test
    void bothDeparturesHaveTheirOffsetAndThereIsNoDepartureTime() throws Exception {
        LocalDateTime dep = LocalDateTime.of(2027, 1, 15, 10, 0);
        FlightView flight = new FlightView("F-1", "route-opo-lis", "CS-TPA", "A320neo", "OPO", "LIS", 277.0, 3.8,
                dep, dep.plusHours(1), "SCHEDULED", 2, dep.plusMinutes(20));

        JsonNode body = json.readTree(json.writeValueAsString(FlightOperationView.of(flight)));

        assertThat(body.get("scheduledDeparture").asText()).isEqualTo("2027-01-15T10:00:00Z");
        assertThat(body.get("estimatedDeparture").asText()).isEqualTo("2027-01-15T10:20:00Z");
        assertThat(body.has("departureTime")).isFalse();
    }

    @Test
    void anotherOffsetIsConvertedToUtc() {
        assertThat(FlightOperationView.toUtc(OffsetDateTime.parse("2027-07-15T11:00:00+01:00")))
                .isEqualTo(LocalDateTime.of(2027, 7, 15, 10, 0));
    }
}
