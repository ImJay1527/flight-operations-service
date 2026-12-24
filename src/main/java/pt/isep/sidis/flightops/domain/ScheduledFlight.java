package pt.isep.sidis.flightops.domain;

import jakarta.persistence.*;
import lombok.Getter;
import pt.isep.sidis.flightops.common.crypto.EncryptedString;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Route and aircraft live in other services, so a flight keeps their ids plus a snapshot of the values this service
 * needs for its own queries. The route assignment is encrypted at rest (P1 p.16); times, status and numbers stay
 * readable because they are used in range queries.
 */
@Entity
@Getter
@Table(name = "scheduled_flight")
public class ScheduledFlight {

    /** Minimum time between two flights of the same aircraft, before and after (overlap check). */
    public static final int TURNAROUND_BUFFER_MINUTES = 30;

    @Id
    private String flightNumber;

    @Column(nullable = false)
    @Convert(converter = EncryptedString.class)
    private String routeId;

    @Column(nullable = false)
    @Convert(converter = EncryptedString.class)
    private String aircraftRegistration;

    // snapshot of the other services' data, taken when the flight is scheduled
    @Column(nullable = false)
    @Convert(converter = EncryptedString.class)
    private String aircraftModel;

    @Column(nullable = false)
    @Convert(converter = EncryptedString.class)
    private String originIata;

    @Column(nullable = false)
    @Convert(converter = EncryptedString.class)
    private String destinationIata;

    @Column(nullable = false)
    private double distanceKm;

    /** fuelCapacity / maxRange of the aircraft model. */
    @Column(nullable = false)
    private double fuelBurnRate;

    @Column(nullable = false)
    private LocalDateTime scheduledDeparture;

    @Column(nullable = false)
    private LocalDateTime scheduledArrival;

    /** When it is now expected to leave (API v3). Null in rows older than Assignment 3: the scheduled time. */
    private LocalDateTime estimatedDeparture;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private FlightStatus status;

    @Version
    private Long version;

    /**
     * Grows with every change, on whichever instance makes it. Copies of a flight on different instances are
     * reconciled by keeping the one with the highest revision.
     */
    @Column(nullable = false, columnDefinition = "bigint default 1")
    private long revision = 1;

    protected ScheduledFlight() {
    }

    public ScheduledFlight(String routeId, String aircraftRegistration, String aircraftModel,
                           String originIata, String destinationIata, double distanceKm, double fuelBurnRate,
                           LocalDateTime scheduledDeparture, LocalDateTime scheduledArrival) {
        this(UUID.randomUUID().toString(), routeId, aircraftRegistration, aircraftModel, originIata, destinationIata,
                distanceKm, fuelBurnRate, scheduledDeparture, scheduledArrival);
    }

    /** With a given flight number: sample data gets the same number on every instance that holds it. */
    public ScheduledFlight(String flightNumber, String routeId, String aircraftRegistration, String aircraftModel,
                           String originIata, String destinationIata, double distanceKm, double fuelBurnRate,
                           LocalDateTime scheduledDeparture, LocalDateTime scheduledArrival) {
        if (routeId == null || routeId.isBlank()) throw new IllegalArgumentException("Flight route cannot be null.");
        if (aircraftRegistration == null || aircraftRegistration.isBlank()) throw new IllegalArgumentException("Aircraft cannot be null.");
        if (scheduledDeparture == null || scheduledArrival == null) throw new IllegalArgumentException("Departure and arrival times must be provided.");
        if (!scheduledArrival.isAfter(scheduledDeparture)) throw new IllegalArgumentException("Arrival time must be after departure time.");

        this.flightNumber = flightNumber;
        this.routeId = routeId;
        this.aircraftRegistration = aircraftRegistration;
        this.aircraftModel = aircraftModel;
        this.originIata = originIata;
        this.destinationIata = destinationIata;
        this.distanceKm = distanceKm;
        this.fuelBurnRate = fuelBurnRate;
        this.scheduledDeparture = scheduledDeparture;
        this.scheduledArrival = scheduledArrival;
        this.estimatedDeparture = scheduledDeparture;
        this.status = FlightStatus.SCHEDULED;
    }

    public LocalDateTime getEstimatedDeparture() {
        return estimatedDeparture == null ? scheduledDeparture : estimatedDeparture;
    }

    /**
     * A new estimate of the departure (a delay, or a delay that got shorter). It is information only: the scheduled
     * times, and the time window that holds the aircraft, stay as they are. False if that already was the estimate.
     */
    public boolean estimateDeparture(LocalDateTime estimate) {
        if (this.status != FlightStatus.SCHEDULED) {
            throw new IllegalStateException("Only a scheduled flight has a new estimated departure; this one is "
                    + status + ".");
        }
        if (estimate.isBefore(this.scheduledDeparture)) {
            throw new IllegalArgumentException("A flight cannot leave before its scheduled departure ("
                    + this.scheduledDeparture + ").");
        }
        if (estimate.equals(getEstimatedDeparture())) {
            return false;
        }
        this.estimatedDeparture = estimate;
        this.revision++;
        return true;
    }

    /** The estimate of another instance's copy, once {@link #updateFromCopy} has found that copy to be newer. */
    public void estimateFromCopy(LocalDateTime estimate) {
        this.estimatedDeparture = estimate;
    }

    /** Step T1 of the SFO saga: the flight holds the aircraft but is not confirmed yet. Only before it is saved. */
    public void holdForSaga() {
        this.status = FlightStatus.PENDING;
    }

    /**
     * Step T4 of the SFO saga: the pending flight becomes SCHEDULED. Retriable, so it may run more than once: a flight
     * that is already SCHEDULED is left as it is (false).
     */
    public boolean confirm() {
        if (this.status == FlightStatus.SCHEDULED) {
            return false;
        }
        if (this.status != FlightStatus.PENDING) {
            throw new IllegalStateException("Only a pending flight can be confirmed; this one is " + status + ".");
        }
        this.status = FlightStatus.SCHEDULED;
        this.revision++;
        return true;
    }

    /**
     * Compensation of step T1: the saga failed, so the pending flight is REJECTED and frees its aircraft. Runs more
     * than once without harm (false when already rejected).
     */
    public boolean reject() {
        if (this.status == FlightStatus.REJECTED) {
            return false;
        }
        if (this.status != FlightStatus.PENDING) {
            throw new IllegalStateException("Only a pending flight can be rejected; this one is " + status + ".");
        }
        this.status = FlightStatus.REJECTED;
        this.revision++;
        return true;
    }

    public void cancel() {
        if (this.status == FlightStatus.PENDING || this.status == FlightStatus.REJECTED) {
            throw new IllegalStateException("Cannot cancel a flight that is " + status
                    + " (its scheduling saga decides what happens to it).");
        }
        if (this.status == FlightStatus.CANCELED) {
            throw new IllegalStateException("This flight is already canceled.");
        }
        if (this.status == FlightStatus.COMPLETED) {
            throw new IllegalStateException("Cannot cancel a completed flight.");
        }
        this.status = FlightStatus.CANCELED;
        this.revision++;
    }

    /**
     * The flight has landed: only a scheduled flight that has departed (it may land before its scheduled arrival,
     * but not before it has left).
     */
    public void complete(LocalDateTime now) {
        if (this.status == FlightStatus.PENDING || this.status == FlightStatus.REJECTED) {
            throw new IllegalStateException("Cannot complete a flight that is " + status + ".");
        }
        if (this.status == FlightStatus.CANCELED) {
            throw new IllegalStateException("Cannot complete a canceled flight.");
        }
        if (this.status == FlightStatus.COMPLETED) {
            throw new IllegalStateException("This flight is already completed.");
        }
        if (now.isBefore(this.scheduledDeparture)) {
            throw new IllegalStateException("Cannot complete a flight before its scheduled departure ("
                    + this.scheduledDeparture + ").");
        }
        this.status = FlightStatus.COMPLETED;
        this.revision++;
    }

    /** Scheduled flight time in hours (departure to arrival). */
    public double durationHours() {
        return Duration.between(scheduledDeparture, scheduledArrival).toMinutes() / 60.0;
    }

    /** Sets the state of a copy received from another instance, before it is first saved here. */
    public void restoreCopyState(FlightStatus status, long revision) {
        this.status = status;
        this.revision = revision;
    }

    /**
     * Takes over the state of another instance's copy if that one is newer: higher revision, or on a tie a later
     * status (a flight only ever goes from PENDING to SCHEDULED or REJECTED, and from SCHEDULED to CANCELED or
     * COMPLETED). Every instance applies the same rule,
     * so all copies end up equal whatever order the updates arrive in. False if nothing changed.
     */
    public boolean updateFromCopy(FlightStatus otherStatus, long otherRevision) {
        boolean newer = otherRevision > revision
                || (otherRevision == revision && otherStatus.ordinal() > status.ordinal());
        if (!newer) {
            return false;
        }
        this.status = otherStatus;
        this.revision = otherRevision;
        return true;
    }
}
