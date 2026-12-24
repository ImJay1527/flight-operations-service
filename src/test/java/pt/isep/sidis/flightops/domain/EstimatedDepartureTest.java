package pt.isep.sidis.flightops.domain;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EstimatedDepartureTest {

    private final LocalDateTime dep = LocalDateTime.of(2027, 1, 15, 10, 0);
    private final ScheduledFlight flight = new ScheduledFlight("F-1", "route-opo-lis", "CS-TPA", "A320neo", "OPO", "LIS",
            277.0, 3.8, dep, dep.plusHours(1));

    @Test
    void aNewFlightIsExpectedToLeaveAsScheduled() {
        assertThat(flight.getEstimatedDeparture()).isEqualTo(dep);
    }

    @Test
    void aDelayChangesTheEstimateAndTheRevisionButNotTheSchedule() {
        assertThat(flight.estimateDeparture(dep.plusMinutes(25))).isTrue();

        assertThat(flight.getEstimatedDeparture()).isEqualTo(dep.plusMinutes(25));
        assertThat(flight.getScheduledDeparture()).isEqualTo(dep);
        assertThat(flight.getRevision()).isEqualTo(2);
        assertThat(flight.estimateDeparture(dep.plusMinutes(25))).isFalse();   // repeated: nothing changes
        assertThat(flight.getRevision()).isEqualTo(2);
    }

    @Test
    void neverBeforeTheScheduleAndOnlyForAScheduledFlight() {
        assertThatThrownBy(() -> flight.estimateDeparture(dep.minusMinutes(1))).isInstanceOf(IllegalArgumentException.class);
        flight.cancel();
        assertThatThrownBy(() -> flight.estimateDeparture(dep.plusMinutes(5))).isInstanceOf(IllegalStateException.class);
    }
}
