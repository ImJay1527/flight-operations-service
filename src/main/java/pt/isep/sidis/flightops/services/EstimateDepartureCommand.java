package pt.isep.sidis.flightops.services;

import java.time.LocalDateTime;

/** Command: the flight is now expected to leave at this time (UTC). */
public record EstimateDepartureCommand(String flightNumber, LocalDateTime estimatedDeparture) {
}
