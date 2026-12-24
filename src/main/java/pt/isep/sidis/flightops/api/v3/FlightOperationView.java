package pt.isep.sidis.flightops.api.v3;

import pt.isep.sidis.flightops.api.dto.FlightView;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * A flight operation in version 3 (variant A0): {@code scheduledDeparture} is the time in the schedule and never
 * changes, {@code estimatedDeparture} is when it is now expected to leave. Every time has its UTC offset (ISO-8601).
 */
public record FlightOperationView(
        String flightNumber,
        String routeId,
        String originIata,
        String destinationIata,
        String aircraftRegistration,
        String aircraftModel,
        OffsetDateTime scheduledDeparture,
        OffsetDateTime estimatedDeparture,
        OffsetDateTime scheduledArrival,
        String status) {

    static FlightOperationView of(FlightView f) {
        return new FlightOperationView(f.flightNumber(), f.routeId(), f.originIata(), f.destinationIata(),
                f.aircraftRegistration(), f.aircraftModel(), withOffset(f.scheduledDeparture()),
                withOffset(f.estimatedDeparture()), withOffset(f.scheduledArrival()), f.status());
    }

    /** Times are kept in UTC. */
    static OffsetDateTime withOffset(LocalDateTime utc) {
        return utc.atOffset(ZoneOffset.UTC);
    }

    static LocalDateTime toUtc(OffsetDateTime t) {
        return t.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }
}
