package pt.isep.sidis.flightops.services;

import java.time.LocalDateTime;

/**
 * Body of POST /internal/flights: a booking forwarded to the instance that owns the aircraft. {@code flightNumber}
 * and {@code pending} are only set for step T1 of the SFO saga (see {@link ScheduleFlightCommand}).
 */
public record InternalBookingRequest(String routeId, String aircraftRegistration,
                                     LocalDateTime departureTime, LocalDateTime arrivalTime,
                                     String flightNumber, Boolean pending) {

    public static InternalBookingRequest of(ScheduleFlightCommand c) {
        return new InternalBookingRequest(c.routeId(), c.aircraftRegistration(), c.departureTime(), c.arrivalTime(),
                c.flightNumber(), c.pending());
    }

    public ScheduleFlightCommand command() {
        return new ScheduleFlightCommand(routeId, aircraftRegistration, departureTime, arrivalTime, flightNumber,
                Boolean.TRUE.equals(pending));
    }
}
