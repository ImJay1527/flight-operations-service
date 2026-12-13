package pt.isep.sidis.flightops.clients;

/**
 * GET /internal/aircraft/{registration} of the Aircraft &amp; Maintenance service (docs/service-contracts.md).
 * {@code certificationCategory} and {@code minRunwayLengthMeters} come from the aircraft's model (Assignment 3): the
 * SFO saga sends them in the T2 command, so the Airports &amp; Routes service checks the airports' certification and
 * rule R2 without calling the Aircraft &amp; Maintenance service. Null when the other service doesn't send them yet.
 */
public record AircraftInfo(
        String registrationNumber,
        String status,          // AVAILABLE | IN_FLIGHT | UNDER_MAINTENANCE | INACTIVE
        String modelName,
        double maxRange,        // km
        double fuelCapacity,    // litres
        int activeCapacity,     // seats in the aircraft's current configuration
        String certificationCategory,       // e.g. CAT_C
        Integer minRunwayLengthMeters) {

    /** Without the model's certification data (Assignment 2 shape). */
    public AircraftInfo(String registrationNumber, String status, String modelName, double maxRange,
                        double fuelCapacity, int activeCapacity) {
        this(registrationNumber, status, modelName, maxRange, fuelCapacity, activeCapacity, null, null);
    }

    public boolean isAvailable() {
        return "AVAILABLE".equals(status);
    }

    public double fuelBurnRate() {
        return fuelCapacity / maxRange;
    }
}
