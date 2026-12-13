package pt.isep.sidis.flightops.domain;

/**
 * Lifecycle of a flight operation. A flight scheduled through the SFO saga starts as PENDING (step T1) and becomes
 * SCHEDULED (step T4) or REJECTED (compensation of T1). The order matters: on equal revisions the later status
 * wins when copies are reconciled ({@link ScheduledFlight#updateFromCopy}).
 */
public enum FlightStatus {
    PENDING,
    SCHEDULED,
    CANCELED,
    COMPLETED,
    REJECTED;

    /**
     * The flight holds its aircraft's time window: SCHEDULED, or PENDING while its saga runs (semantic lock, a
     * countermeasure for the lack of isolation between sagas).
     */
    public boolean holdsAircraft() {
        return this == PENDING || this == SCHEDULED;
    }

    /** The flight never flies: cancelled, or rejected by its saga. Left out of the reports and the departures. */
    public boolean isVoid() {
        return this == CANCELED || this == REJECTED;
    }

    public static boolean isVoid(String status) {
        return valueOf(status).isVoid();
    }
}
