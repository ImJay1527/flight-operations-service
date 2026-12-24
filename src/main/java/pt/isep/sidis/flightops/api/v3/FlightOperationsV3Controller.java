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
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import pt.isep.sidis.flightops.common.security.Access;
import pt.isep.sidis.flightops.common.exceptions.ResourceNotFoundException;
import pt.isep.sidis.flightops.common.exceptions.ServiceUnavailableException;
import pt.isep.sidis.flightops.saga.SagaStore;
import pt.isep.sidis.flightops.saga.SfoOrchestrator;
import pt.isep.sidis.flightops.saga.SfoSaga;
import pt.isep.sidis.flightops.services.CancelFlightCommand;
import pt.isep.sidis.flightops.services.CompleteFlightCommand;
import pt.isep.sidis.flightops.services.EstimateDepartureCommand;
import pt.isep.sidis.flightops.services.FlightCommandService;
import pt.isep.sidis.flightops.services.FlightLookup;
import pt.isep.sidis.flightops.services.FlightQueries;

import java.net.URI;
import java.security.Principal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * API v3 (Assignment 3). Scheduling a flight operation is the SFO saga: the answer comes before the saga ends (202
 * Accepted), and the saga's state is at the Location URL. The representation has {@code scheduledDeparture} and
 * {@code estimatedDeparture} instead of version 2's {@code departureTime} (variant A0, {@link FlightOperationView}).
 */
@RestController
@RequestMapping("/api/v3")
@Tag(name = "Flight operations v3", description = "Scheduling through the SFO saga; scheduled and estimated departure")
public class FlightOperationsV3Controller {

    private final ObjectProvider<SfoOrchestrator> orchestrator;
    private final ObjectProvider<SagaStore> sagas;
    private final FlightQueries queries;
    private final FlightCommandService commands;

    public FlightOperationsV3Controller(ObjectProvider<SfoOrchestrator> orchestrator, ObjectProvider<SagaStore> sagas,
                                        FlightQueries queries, FlightCommandService commands) {
        this.orchestrator = orchestrator;
        this.sagas = sagas;
        this.queries = queries;
        this.commands = commands;
    }

    /** Times with their UTC offset (ISO-8601), e.g. 2026-12-22T10:00:00Z or 2026-12-22T11:00:00+01:00. */
    public record ScheduleFlightOperationRequest(
            @NotBlank String routeId,
            @NotBlank String aircraftRegistration,
            @NotNull @Future OffsetDateTime scheduledDeparture,
            @NotNull @Future OffsetDateTime scheduledArrival) {
    }

    public record EstimatedDepartureRequest(@NotNull OffsetDateTime estimatedDeparture) {
    }

    public record SagaStep(Instant at, String state, String entry) {
    }

    public record SagaView(String sagaId, String flightNumber, String state, boolean finished, String reason,
                           String routeId, String aircraftRegistration, OffsetDateTime scheduledDeparture,
                           OffsetDateTime scheduledArrival, String startedBy, Instant startedAt, String traceId,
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
    @PreAuthorize(Access.PLAN_FLIGHTS)
    @PostMapping("/flight-operations")
    public ResponseEntity<SagaView> schedule(@Valid @RequestBody ScheduleFlightOperationRequest request,
                                             Principal principal) {
        SfoOrchestrator sfo = orchestrator.getIfAvailable();
        if (sfo == null) {
            throw new ServiceUnavailableException("The SFO saga needs the message broker (messaging is off here)");
        }
        SfoSaga saga = sfo.start(request.routeId(), request.aircraftRegistration(),
                FlightOperationView.toUtc(request.scheduledDeparture()),
                FlightOperationView.toUtc(request.scheduledArrival()), principal == null ? "anonymous" : principal.getName());
        return ResponseEntity.accepted().location(URI.create("/api/v3/sagas/" + saga.sagaId())).body(view(saga));
    }

    @Operation(summary = "One flight operation, PENDING or REJECTED ones too")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "The flight operation; X-Data-Stale if Airports & Routes is unavailable"),
            @ApiResponse(responseCode = "404", description = "No such flight operation"),
            @ApiResponse(responseCode = "503", description = "Not found, but the instances that may hold it did not answer")
    })
    @PreAuthorize(Access.READ_FLIGHTS)
    @GetMapping("/flight-operations/{flightNumber}")
    public ResponseEntity<FlightOperationView> byNumber(@PathVariable String flightNumber) {
        FlightLookup lookup = queries.flight(flightNumber);
        return ResponseEntity.ok().header("X-Data-Source", lookup.source()).body(FlightOperationView.of(lookup.flight()));
    }

    @Operation(summary = "The flight operations of an aircraft")
    @PreAuthorize(Access.READ_FLIGHTS)
    @GetMapping("/flight-operations")
    public List<FlightOperationView> ofAircraft(@RequestParam String aircraft) {
        return queries.flightsOfAircraft(aircraft).stream().map(FlightOperationView::of).toList();
    }

    @Operation(summary = "New estimated departure (a delay); the scheduled times do not change")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "The flight operation with its new estimate"),
            @ApiResponse(responseCode = "400", description = "The estimate is before the scheduled departure"),
            @ApiResponse(responseCode = "409", description = "The flight operation is not SCHEDULED")
    })
    @PreAuthorize(Access.PLAN_FLIGHTS)
    @PatchMapping("/flight-operations/{flightNumber}/estimated-departure")
    public FlightOperationView estimateDeparture(@PathVariable String flightNumber,
                                                 @Valid @RequestBody EstimatedDepartureRequest request) {
        return FlightOperationView.of(commands.handle(new EstimateDepartureCommand(flightNumber,
                FlightOperationView.toUtc(request.estimatedDeparture()))));
    }

    @Operation(summary = "Cancel a flight operation")
    @PreAuthorize(Access.PLAN_FLIGHTS)
    @PatchMapping("/flight-operations/{flightNumber}/cancel")
    public FlightOperationView cancel(@PathVariable String flightNumber) {
        return FlightOperationView.of(commands.handle(new CancelFlightCommand(flightNumber)));
    }

    @Operation(summary = "Mark a flight operation as completed (landed)")
    @PreAuthorize(Access.PLAN_FLIGHTS)
    @PatchMapping("/flight-operations/{flightNumber}/complete")
    public FlightOperationView complete(@PathVariable String flightNumber) {
        return FlightOperationView.of(commands.handle(new CompleteFlightCommand(flightNumber)));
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
                s.routeId(), s.aircraftRegistration(), FlightOperationView.withOffset(s.departure()),
                FlightOperationView.withOffset(s.arrival()), s.startedBy(), s.createdAt(), traceId(s), steps);
    }

    /** To find the saga in Jaeger. A traceparent is version-traceId-spanId-flags. */
    private static String traceId(SfoSaga s) {
        return s.traceparent() == null ? null : s.traceparent().split("-")[1];
    }
}
