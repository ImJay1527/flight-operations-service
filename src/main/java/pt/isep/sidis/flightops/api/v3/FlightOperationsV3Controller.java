package pt.isep.sidis.flightops.api.v3;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Future;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import pt.isep.sidis.flightops.common.exceptions.ResourceNotFoundException;
import pt.isep.sidis.flightops.common.exceptions.ServiceUnavailableException;
import pt.isep.sidis.flightops.saga.SagaStore;
import pt.isep.sidis.flightops.saga.SfoOrchestrator;
import pt.isep.sidis.flightops.saga.SfoSaga;

import java.net.URI;
import java.security.Principal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * API v3 (Assignment 3): scheduling a flight operation is the SFO saga. The answer comes before the saga ends
 * (202 Accepted): the saga's state is at the Location URL.
 */
@RestController
@RequestMapping("/api/v3")
@Tag(name = "Flight operations v3", description = "Scheduling through the SFO saga (Assignment 3)")
public class FlightOperationsV3Controller {

    private final ObjectProvider<SfoOrchestrator> orchestrator;
    private final ObjectProvider<SagaStore> sagas;

    public FlightOperationsV3Controller(ObjectProvider<SfoOrchestrator> orchestrator, ObjectProvider<SagaStore> sagas) {
        this.orchestrator = orchestrator;
        this.sagas = sagas;
    }

    /** Times with their UTC offset (ISO-8601), e.g. 2026-12-22T10:00:00Z or 2026-12-22T11:00:00+01:00. */
    public record ScheduleFlightOperationRequest(
            @NotBlank String routeId,
            @NotBlank String aircraftRegistration,
            @NotNull @Future OffsetDateTime scheduledDeparture,
            @NotNull @Future OffsetDateTime scheduledArrival) {
    }

    public record SagaStep(Instant at, String state, String entry) {
    }

    public record SagaView(String sagaId, String flightNumber, String state, boolean finished, String reason,
                           String routeId, String aircraftRegistration, OffsetDateTime scheduledDeparture,
                           OffsetDateTime scheduledArrival, String startedBy, Instant startedAt,
                           List<SagaStep> steps) {
    }

    @Operation(summary = "Schedule a flight operation (SFO saga): T1 here, then T2 (Airports & Routes), T3 (Aircraft & "
            + "Maintenance) and T4 (here), or their compensations")
    @ApiResponses({
            @ApiResponse(responseCode = "202", description = "T1 done (flight PENDING), saga running; Location: its state"),
            @ApiResponse(responseCode = "400", description = "Invalid input (e.g. arrival before departure)"),
            @ApiResponse(responseCode = "404", description = "Route or aircraft not found"),
            @ApiResponse(responseCode = "409", description = "T1 refused: the aircraft already holds that time window"),
            @ApiResponse(responseCode = "503", description = "The saga cannot run now (broker or a service unavailable)")
    })
    @PreAuthorize("hasAnyRole('ATCC', 'FLIGHT_PLANNER', 'ADMIN')")
    @PostMapping("/flight-operations")
    public ResponseEntity<SagaView> schedule(@Valid @RequestBody ScheduleFlightOperationRequest request,
                                             Principal principal) {
        SfoOrchestrator sfo = orchestrator.getIfAvailable();
        if (sfo == null) {
            throw new ServiceUnavailableException("The SFO saga needs the message broker (messaging is off here)");
        }
        SfoSaga saga = sfo.start(request.routeId(), request.aircraftRegistration(), utc(request.scheduledDeparture()),
                utc(request.scheduledArrival()), principal == null ? "anonymous" : principal.getName());
        return ResponseEntity.accepted().location(URI.create("/api/v3/sagas/" + saga.sagaId())).body(view(saga));
    }

    @Operation(summary = "State of an SFO saga and what happened to it")
    @GetMapping("/sagas/{sagaId}")
    public SagaView saga(@PathVariable String sagaId) {
        SagaStore store = sagas.getIfAvailable();
        if (store == null) {
            throw new ServiceUnavailableException("The SFO saga needs the message broker (messaging is off here)");
        }
        return store.find(sagaId).map(this::view)
                .orElseThrow(() -> new ResourceNotFoundException("Saga not found: " + sagaId));
    }

    private SagaView view(SfoSaga s) {
        SagaStore store = sagas.getIfAvailable();
        List<SagaStep> steps = store == null ? List.of() : store.history(s.sagaId()).stream()
                .map(e -> new SagaStep(e.at(), e.state(), e.entry())).toList();
        return new SagaView(s.sagaId(), s.flightNumber(), s.state().name(), s.state().isFinished(), s.reason(),
                s.routeId(), s.aircraftRegistration(), s.departure().atOffset(ZoneOffset.UTC),
                s.arrival().atOffset(ZoneOffset.UTC), s.startedBy(), s.createdAt(), steps);
    }

    /** Times are kept in UTC. */
    private static LocalDateTime utc(OffsetDateTime t) {
        return t.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }
}
