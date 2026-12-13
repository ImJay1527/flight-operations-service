package pt.isep.sidis.flightops.services;

import java.time.LocalDateTime;

/**
 * Command (CQRS write side): "assign this aircraft to this route at these times" (US212).
 *
 * @param flightNumber the number to give the flight, or null for a new random one. The SFO saga chooses it before
 *                     step T1, so a T1 that is repeated (retried, or resumed by another replica) books nothing twice.
 * @param pending      true for step T1 of the SFO saga: the flight is created PENDING and holds the aircraft until
 *                     the saga confirms (T4) or rejects it (compensation of T1)
 */
public record ScheduleFlightCommand(String routeId, String aircraftRegistration,
                                    LocalDateTime departureTime, LocalDateTime arrivalTime,
                                    String flightNumber, boolean pending) {

    /** A direct booking (API v2): SCHEDULED at once, with a new flight number. */
    public ScheduleFlightCommand(String routeId, String aircraftRegistration,
                                 LocalDateTime departureTime, LocalDateTime arrivalTime) {
        this(routeId, aircraftRegistration, departureTime, arrivalTime, null, false);
    }
}
