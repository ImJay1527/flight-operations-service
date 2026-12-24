package pt.isep.sidis.flightops.clients;

import java.time.Instant;
import java.util.List;

/**
 * An instance's copies of the other services' data (GET /internal/copies), each with the moment it was true. In a
 * route only the IATA codes of the airports are filled: their data is in {@code airports}.
 */
public record ReferenceCopies(List<Aircraft> aircraft, List<Airport> airports, List<Route> routes) {

    public record Aircraft(AircraftInfo data, Instant asOf) {
    }

    public record Airport(AirportInfo data, Instant asOf) {
    }

    public record Route(RouteInfo data, Instant asOf) {
    }
}
