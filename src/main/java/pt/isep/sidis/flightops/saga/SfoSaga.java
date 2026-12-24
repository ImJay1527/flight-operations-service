package pt.isep.sidis.flightops.saga;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * One SFO saga instance, as kept in the saga store ({@link SagaStore}). It also holds the command it is waiting to
 * send ({@code pending*}): the state change and the command are written in one transaction, so a replica that
 * stops after the commit loses nothing (an outbox inside the saga row). A command keeps its {@code eventId} when it
 * is sent again; every new command (a compensation too) gets a new one.
 */
public final class SfoSaga {

    private final String sagaId;
    private final String flightNumber;
    private final String routeId;
    private final String aircraftRegistration;
    /** UTC. */
    private final LocalDateTime departure;
    private final LocalDateTime arrival;
    private final String certificationCategory;
    private final Integer minRunwayLengthMeters;
    /** Who asked for it (the user of the JWT): the saga is part of the audit trail. */
    private final String startedBy;
    private final Instant createdAt;

    private SagaState state;
    private String pendingEventId;
    private String pendingRoutingKey;
    private String pendingPayload;
    private boolean pendingSent;
    private String reason;
    /** The trace of the request that started the saga (W3C traceparent); null without one. */
    private String traceparent;
    private int version;
    private Instant updatedAt;

    @SuppressWarnings("java:S107")
    SfoSaga(String sagaId, String flightNumber, String routeId, String aircraftRegistration, LocalDateTime departure,
            LocalDateTime arrival, String certificationCategory, Integer minRunwayLengthMeters, String startedBy,
            Instant createdAt, SagaState state, String pendingEventId, String pendingRoutingKey, String pendingPayload,
            boolean pendingSent, String reason, int version, Instant updatedAt, String traceparent) {
        this.sagaId = sagaId;
        this.flightNumber = flightNumber;
        this.routeId = routeId;
        this.aircraftRegistration = aircraftRegistration;
        this.departure = departure;
        this.arrival = arrival;
        this.certificationCategory = certificationCategory;
        this.minRunwayLengthMeters = minRunwayLengthMeters;
        this.startedBy = startedBy;
        this.createdAt = createdAt;
        this.state = state;
        this.pendingEventId = pendingEventId;
        this.pendingRoutingKey = pendingRoutingKey;
        this.pendingPayload = pendingPayload;
        this.pendingSent = pendingSent;
        this.reason = reason;
        this.version = version;
        this.updatedAt = updatedAt;
        this.traceparent = traceparent;
    }

    /** A new saga, before T1. The flight number is chosen here, so a repeated T1 books nothing twice. */
    public static SfoSaga start(String routeId, String aircraftRegistration, LocalDateTime departure,
                                LocalDateTime arrival, String certificationCategory, Integer minRunwayLengthMeters,
                                String startedBy) {
        Instant now = Instant.now();
        return new SfoSaga(UUID.randomUUID().toString(), UUID.randomUUID().toString(), routeId,
                aircraftRegistration.toUpperCase(), departure, arrival, certificationCategory, minRunwayLengthMeters,
                startedBy, now, SagaState.BOOKING_T1, null, null, null, true, null, 0, now, null);
    }

    /** Moves to {@code next} and queues {@code command} (sent by {@link SagaCommandRelay} after the commit). */
    void send(SagaState next, SagaCommand command) {
        this.state = next;
        this.pendingEventId = command.eventId();
        this.pendingRoutingKey = command.routingKey();
        this.pendingPayload = command.payload();
        this.pendingSent = false;
    }

    /** Moves to a state with no command to send (a local step, or the end). */
    void moveTo(SagaState next) {
        this.state = next;
        this.pendingEventId = null;
        this.pendingRoutingKey = null;
        this.pendingPayload = null;
        this.pendingSent = true;
    }

    /** Set once, before the saga is stored. */
    void tracedBy(String traceparent) {
        this.traceparent = traceparent;
    }

    void failBecause(String reason) {
        if (this.reason == null) {
            this.reason = reason;
        }
    }

    /** Saved: the store raised the version. */
    void saved(int newVersion, Instant at) {
        this.version = newVersion;
        this.updatedAt = at;
    }

    public String sagaId() { return sagaId; }
    public String flightNumber() { return flightNumber; }
    public String routeId() { return routeId; }
    public String aircraftRegistration() { return aircraftRegistration; }
    public LocalDateTime departure() { return departure; }
    public LocalDateTime arrival() { return arrival; }
    public String certificationCategory() { return certificationCategory; }
    public Integer minRunwayLengthMeters() { return minRunwayLengthMeters; }
    public String startedBy() { return startedBy; }
    public Instant createdAt() { return createdAt; }
    public SagaState state() { return state; }
    public String pendingEventId() { return pendingEventId; }
    public String pendingRoutingKey() { return pendingRoutingKey; }
    public String pendingPayload() { return pendingPayload; }
    public boolean pendingSent() { return pendingSent; }
    public String reason() { return reason; }
    public String traceparent() { return traceparent; }
    public int version() { return version; }
    public Instant updatedAt() { return updatedAt; }
}
