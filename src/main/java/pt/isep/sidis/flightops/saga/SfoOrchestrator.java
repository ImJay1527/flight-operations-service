package pt.isep.sidis.flightops.saga;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.OptimisticLockingFailureException;
import pt.isep.sidis.flightops.clients.AircraftDirectory;
import pt.isep.sidis.flightops.clients.AircraftInfo;
import pt.isep.sidis.flightops.clients.RouteDirectory;
import pt.isep.sidis.flightops.common.exceptions.ResourceNotFoundException;
import pt.isep.sidis.flightops.services.FlightCommandService;
import pt.isep.sidis.flightops.services.ScheduleFlightCommand;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.EnumSet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The orchestrator of the "Schedule Flight Operation" saga (WP1 a). See {@link SagaState} for the steps and the
 * transitions. Every replica runs one; they share the saga store, so any of them can take a reply.
 *
 * <ul>
 *   <li>{@link #start}: T1 here (the flight is created PENDING on the instance that holds the aircraft), then the
 *       T2 command is queued. A T1 that is refused ends the saga at once (nothing to compensate). While Airports
 *       &amp; Routes is unavailable no saga starts (503): T2 could not run, and its PENDING flight would hold the
 *       aircraft for nothing. From T1 on, the saga makes no HTTP call to a participant.</li>
 *   <li>{@link #onReply}: a participant's reply moves the saga on. A reply whose eventId is not the one of the
 *       command the saga waits for (a duplicate, or one that arrives late) changes nothing.</li>
 *   <li>{@link #onFlightCancelled}: a flight the saga had scheduled was cancelled; its aircraft and its slot are
 *       released.</li>
 *   <li>The local steps (T4, and the compensation of T1) are retried until they succeed: by the replica that took
 *       the reply, and else by any replica's sweep ({@code sweep-interval-ms}).</li>
 *   <li>The sweep also resumes the sagas of a replica that stopped: a command without a reply for
 *       {@code resend-after-ms} is sent again (same eventId, so the participant drops it if it had it), and a saga
 *       stuck in T1 for {@code t1-timeout-ms} is compensated.</li>
 * </ul>
 */
public class SfoOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(SfoOrchestrator.class);
    private static final int MAX_CONFLICT_RETRIES = 5;

    private final SagaStore store;
    private final FlightCommandService commands;
    private final AircraftDirectory aircraft;
    private final RouteDirectory airportsRoutes;
    private final SagaCommandRelay relay;
    private final ObjectMapper json;
    private final SagaMetrics metrics;
    private final SagaTracing tracing;
    private final Duration resendAfter;
    private final Duration t1Timeout;
    private final ScheduledExecutorService sweeper = Executors.newSingleThreadScheduledExecutor(
            r -> new Thread(r, "saga-sweeper"));

    public SfoOrchestrator(SagaStore store, FlightCommandService commands, AircraftDirectory aircraft,
                           RouteDirectory airportsRoutes, SagaCommandRelay relay, ObjectMapper json,
                           SagaMetrics metrics, SagaTracing tracing, long sweepIntervalMs, long resendAfterMs, long t1TimeoutMs) {
        this.store = store;
        this.commands = commands;
        this.aircraft = aircraft;
        this.airportsRoutes = airportsRoutes;
        this.relay = relay;
        this.json = json;
        this.metrics = metrics;
        this.tracing = tracing;
        this.resendAfter = Duration.ofMillis(resendAfterMs);
        this.t1Timeout = Duration.ofMillis(t1TimeoutMs);
        sweeper.scheduleWithFixedDelay(this::sweepSafely, sweepIntervalMs, sweepIntervalMs, TimeUnit.MILLISECONDS);
    }

    /**
     * Starts a saga: T1 now, T2 queued. Errors of T1 reach the caller as they are (400, 404, 409, 503), and the saga
     * is recorded as REJECTED (refused) or REJECTING (T1's outcome unknown: compensated to be safe).
     */
    public SfoSaga start(String routeId, String aircraftRegistration, LocalDateTime departure, LocalDateTime arrival,
                         String startedBy) {
        if (!arrival.isAfter(departure)) {
            throw new IllegalArgumentException("Arrival time must be after departure time.");
        }
        AircraftInfo info = aircraft.getAircraft(aircraftRegistration);   // this instance's copy: no call in the saga
        airportsRoutes.getRoute(routeId);   // asks the service itself: 503 while it is unavailable, 404 if no such route
        SfoSaga saga = SfoSaga.start(routeId, aircraftRegistration, departure, arrival, info.certificationCategory(),
                info.minRunwayLengthMeters(), startedBy);
        saga.tracedBy(tracing.current());
        try (MDC.MDCCloseable ignored = SagaTracing.logged(saga.sagaId())) {
            return run(saga);
        }
    }

    private SfoSaga run(SfoSaga saga) {
        store.insert(saga, "Started by " + saga.startedBy() + ": flight " + saga.flightNumber() + ", aircraft "
                + saga.aircraftRegistration() + ", route " + saga.routeId());
        log.info("Saga {} started: flight {}, aircraft {}, route {}", saga.sagaId(), saga.flightNumber(),
                saga.aircraftRegistration(), saga.routeId());
        metrics.started();
        try {
            commands.handle(new ScheduleFlightCommand(saga.routeId(), saga.aircraftRegistration(), saga.departure(),
                    saga.arrival(), saga.flightNumber(), true));
        } catch (IllegalArgumentException | IllegalStateException | ResourceNotFoundException refused) {
            saga.failBecause("T1 refused: " + refused.getMessage());
            saga.moveTo(SagaState.REJECTED);
            store.update(saga, saga.reason());
            metrics.refused();
            throw refused;
        } catch (RuntimeException unknown) {
            saga.failBecause("T1 outcome unknown: " + unknown.getMessage());
            saga.moveTo(SagaState.REJECTING);
            store.update(saga, saga.reason());
            throw unknown;
        }
        saga.send(SagaState.AWAITING_T2, SagaCommand.reserveSlot(saga, json));
        store.update(saga, "T1 done: flight " + saga.flightNumber() + " PENDING; ReserveSlot sent (T2)");
        relay.wakeUp();
        return saga;
    }

    /** A participant's reply. Idempotent: only the reply to the command the saga waits for changes it. */
    public void onReply(SagaReply reply) {
        try (MDC.MDCCloseable ignored = SagaTracing.logged(reply.sagaId())) {
            handle(reply);
        }
    }

    private void handle(SagaReply reply) {
        for (int attempt = 1; ; attempt++) {
            SfoSaga saga = store.find(reply.sagaId()).orElse(null);
            if (saga == null) {
                log.warn("Reply {} for unknown saga {}: ignored", reply.eventId(), reply.sagaId());
                return;
            }
            if (!saga.state().awaitsReply() || !reply.eventId().equals(saga.pendingEventId())) {
                log.info("Saga {} ({}): reply {} {} is a duplicate or late, ignored", saga.sagaId(), saga.state(),
                        reply.eventId(), reply.result());
                return;
            }
            String entry = advance(saga, reply);
            try {
                store.update(saga, entry);
            } catch (OptimisticLockingFailureException conflict) {
                if (attempt >= MAX_CONFLICT_RETRIES) {
                    throw conflict;
                }
                continue;   // another replica changed it: read it again
            }
            log.info("Saga {}: {}", saga.sagaId(), entry);
            if (saga.state().hasLocalStep()) {
                runLocalStep(saga);
            } else if (saga.state() == SagaState.CANCELED) {
                metrics.cancelled();
            }
            relay.wakeUp();
            return;
        }
    }

    /**
     * The flight was cancelled (API v2 or v3, on any replica): what its saga reserved is released, T3 first and then
     * T2. Idempotent: a repeated event finds the saga already releasing, or CANCELED. The saga may still be
     * CONFIRMING, if the replica that did T4 stopped before saving it.
     */
    public void onFlightCancelled(String flightNumber) {
        for (int attempt = 1; ; attempt++) {
            SfoSaga saga = store.findByFlight(flightNumber).orElse(null);
            if (saga == null || (saga.state() != SagaState.SCHEDULED && saga.state() != SagaState.CONFIRMING)) {
                log.debug("Flight {} cancelled: nothing to release ({})", flightNumber,
                        saga == null ? "no saga" : saga.state());
                return;
            }
            saga.send(SagaState.RELEASING_T3, SagaCommand.releaseAircraft(saga, json));
            try {
                store.update(saga, "Flight " + flightNumber + " cancelled; ReleaseAircraft sent");
            } catch (OptimisticLockingFailureException conflict) {
                if (attempt >= MAX_CONFLICT_RETRIES) {
                    throw conflict;
                }
                continue;
            }
            try (MDC.MDCCloseable ignored = SagaTracing.logged(saga.sagaId())) {
                log.info("Saga {}: flight {} cancelled, releasing its aircraft and its slot", saga.sagaId(),
                        flightNumber);
            }
            relay.wakeUp();
            return;
        }
    }

    private String advance(SfoSaga saga, SagaReply reply) {
        String result = reply.result();
        String why = reply.reason() == null ? "" : " (" + reply.reason() + ")";
        switch (saga.state()) {
            case AWAITING_T2 -> {
                if (SagaReply.RESERVED.equals(result)) {
                    saga.send(SagaState.AWAITING_T3, SagaCommand.reserveAircraft(saga, json));
                    return "T2 RESERVED" + why + "; ReserveAircraft sent (T3)";
                }
                saga.failBecause("T2 rejected" + why);
                saga.moveTo(SagaState.REJECTING);
                return "T2 " + result + why + "; compensating T1";
            }
            case AWAITING_T3 -> {
                if (SagaReply.RESERVED.equals(result)) {
                    saga.moveTo(SagaState.CONFIRMING);
                    return "T3 RESERVED" + why + " (pivot); confirming the flight (T4)";
                }
                saga.failBecause("T3 rejected" + why);
                saga.send(SagaState.COMPENSATING_T2, SagaCommand.releaseSlot(saga, json));
                return "T3 " + result + why + "; ReleaseSlot sent (compensation of T2)";
            }
            case COMPENSATING_T2 -> {
                saga.moveTo(SagaState.REJECTING);
                return "T2 compensated (" + result + "); compensating T1";
            }
            case RELEASING_T3 -> {
                saga.send(SagaState.RELEASING_T2, SagaCommand.releaseSlot(saga, json));
                return "Aircraft released (" + result + "); ReleaseSlot sent";
            }
            case RELEASING_T2 -> {
                saga.moveTo(SagaState.CANCELED);
                return "Slot released (" + result + "); flight " + saga.flightNumber() + " CANCELED";
            }
            default -> throw new IllegalStateException("Saga " + saga.sagaId() + " does not wait for a reply");
        }
    }

    /** T4, or the compensation of T1. Both are idempotent: a second run (another replica, the sweep) is harmless. */
    void runLocalStep(SfoSaga saga) {
        try {
            if (saga.state() == SagaState.CONFIRMING) {
                commands.confirm(saga.flightNumber());
                saga.moveTo(SagaState.SCHEDULED);
                store.update(saga, "T4 done: flight " + saga.flightNumber() + " SCHEDULED");
                metrics.completed(saga);
            } else if (saga.state() == SagaState.REJECTING) {
                try {
                    commands.reject(saga.flightNumber());
                } catch (ResourceNotFoundException neverBooked) {
                    // T1 never created it: nothing to compensate
                }
                saga.moveTo(SagaState.REJECTED);
                store.update(saga, "T1 compensated: flight " + saga.flightNumber() + " REJECTED");
                metrics.compensated(saga);
            }
            log.info("Saga {}: {}", saga.sagaId(), saga.state());
        } catch (OptimisticLockingFailureException doneElsewhere) {
            log.debug("Saga {}: local step done by another replica", saga.sagaId());
        } catch (RuntimeException e) {
            log.warn("Saga {}: {} failed, will retry: {}", saga.sagaId(), saga.state(), e.getMessage());
        }
    }

    private void sweepSafely() {
        try {
            sweep(Instant.now());
        } catch (RuntimeException e) {
            log.warn("Saga sweep failed, will retry: {}", e.getMessage());
        }
    }

    /** Resumes what is left: local steps, commands without a reply, a T1 that never finished. */
    void sweep(Instant now) {
        for (SfoSaga saga : store.inStatesSince(EnumSet.of(SagaState.CONFIRMING, SagaState.REJECTING),
                now.minusSeconds(1), 50)) {
            try (MDC.MDCCloseable ignored = SagaTracing.logged(saga.sagaId())) {
                runLocalStep(saga);
            }
        }
        for (SfoSaga saga : store.inStatesSince(EnumSet.of(SagaState.AWAITING_T2, SagaState.AWAITING_T3,
                SagaState.COMPENSATING_T2, SagaState.RELEASING_T3, SagaState.RELEASING_T2), now.minus(resendAfter), 50)) {
            if (saga.pendingSent() && store.markForResend(saga.sagaId(), saga.pendingEventId())) {
                log.warn("Saga {}: no reply to {} for {} s, sending it again", saga.sagaId(), saga.pendingRoutingKey(),
                        resendAfter.toSeconds());
                relay.wakeUp();
            }
        }
        for (SfoSaga saga : store.inStatesSince(EnumSet.of(SagaState.BOOKING_T1), now.minus(t1Timeout), 50)) {
            saga.failBecause("T1 did not finish (the replica running it stopped)");
            saga.moveTo(SagaState.REJECTING);
            try {
                store.update(saga, saga.reason() + "; compensating T1");
                runLocalStep(saga);
            } catch (OptimisticLockingFailureException e) {
                log.debug("Saga {}: changed meanwhile", saga.sagaId());
            }
        }
    }

    @PreDestroy
    void shutdown() {
        sweeper.shutdownNow();
    }
}
