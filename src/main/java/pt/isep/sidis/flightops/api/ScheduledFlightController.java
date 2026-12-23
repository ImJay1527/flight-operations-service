package pt.isep.sidis.flightops.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.hateoas.CollectionModel;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import pt.isep.sidis.flightops.api.dto.CreateScheduledFlightDTO;
import pt.isep.sidis.flightops.api.dto.DeparturesBoardResponseDTO;
import pt.isep.sidis.flightops.api.dto.ScheduledFlightResponseDTO;
import pt.isep.sidis.flightops.api.dto.FlightView;
import pt.isep.sidis.flightops.services.Booking;
import pt.isep.sidis.flightops.services.FlightLookup;
import pt.isep.sidis.flightops.services.CancelFlightCommand;
import pt.isep.sidis.flightops.services.CompleteFlightCommand;
import pt.isep.sidis.flightops.services.FlightCommandService;
import pt.isep.sidis.flightops.services.FlightQueries;
import pt.isep.sidis.flightops.services.ScheduleFlightCommand;

import java.util.List;

import static org.springframework.hateoas.server.mvc.WebMvcLinkBuilder.linkTo;
import static org.springframework.hateoas.server.mvc.WebMvcLinkBuilder.methodOn;

@RestController
@RequestMapping("/api/scheduled-flights")
@RequiredArgsConstructor
@Tag(name = "Scheduled Flights", description = "Endpoints para agendamento de voos e gestão da frota nas rotas (WP#3B)")
public class ScheduledFlightController {

    // CQRS: changes go to the command side, reads to the query side
    private final FlightCommandService commands;
    private final FlightQueries queries;
    private final ScheduledFlightModelAssembler assembler;

    @Operation(deprecated = true, summary = "US212: Assign an aircraft to a route for a specific date and time",
               description = "Creates a new scheduled flight ensuring no time overlap for the aircraft. Requires ATCC role.")
    @ApiResponses(value = {
        @ApiResponse(responseCode = "201", description = "Scheduled flight created; the Location header is its URL"),
        @ApiResponse(responseCode = "400", description = "Invalid input data or arrival time before departure"),
        @ApiResponse(responseCode = "401", description = "Missing or invalid JWT token"),
        @ApiResponse(responseCode = "403", description = "Insufficient role — ATCC required"),
        @ApiResponse(responseCode = "404", description = "Flight route or aircraft not found"),
        @ApiResponse(responseCode = "503", description = "Aircraft & Maintenance or Airports & Routes could not be reached, or the aircraft's instance did not answer in time (Retry-After: 10)"),
        @ApiResponse(responseCode = "409", description = "Concurrency conflict: Aircraft already scheduled for another flight during this timeframe")
    })
    @PreAuthorize("hasRole('ATCC')")
    @PostMapping
    public ResponseEntity<ScheduledFlightResponseDTO> scheduleFlight(
            @Valid @RequestBody CreateScheduledFlightDTO dto) {

        Booking booking = commands.handle(new ScheduleFlightCommand(
                dto.getRouteId(),
                dto.getAircraftRegistration(),
                dto.getDepartureTime(),
                dto.getArrivalTime()));

        // X-Stored-On: the instance that made the booking (the aircraft's owner, or its backup while the owner is down)
        // X-Replicas: every instance that keeps a copy of the flight
        // 201 Created + Location: where the new flight can be read (RFC 9110 15.3.2)
        return ResponseEntity.created(linkTo(methodOn(ScheduledFlightController.class)
                        .getFlightById(booking.flight().flightNumber())).toUri())
                .header("X-Stored-On", booking.storedOn())
                .header("X-Replicas", String.join(",", booking.replicas()))
                .body(assembler.toModel(booking.flight()));
    }

    @Operation(deprecated = true, summary = "US213: View all scheduled flights for a specific aircraft",
               description = "Returns a HATEOAS collection of all scheduled flights associated with a given aircraft registration. Requires ATCC role.")
    @ApiResponses(value = {
        @ApiResponse(responseCode = "200", description = "List of scheduled flights returned successfully"),
        @ApiResponse(responseCode = "401", description = "Missing or invalid JWT token"),
        @ApiResponse(responseCode = "403", description = "Insufficient role — ATCC required"),
        @ApiResponse(responseCode = "404", description = "Aircraft not found"),
        @ApiResponse(responseCode = "503", description = "Aircraft & Maintenance could not be reached (Retry-After: 10)")
    })
    @PreAuthorize("hasRole('ATCC')")
    @GetMapping("/aircraft/{registration}")
    public ResponseEntity<CollectionModel<ScheduledFlightResponseDTO>> getFlightsByAircraft(
            @PathVariable String registration) {

        List<FlightView> flights = queries.flightsOfAircraft(registration);

        CollectionModel<ScheduledFlightResponseDTO> collectionModel = assembler.toCollectionModel(flights);
        collectionModel.add(linkTo(methodOn(ScheduledFlightController.class)
                .getFlightsByAircraft(registration)).withSelfRel());

        return ResponseEntity.ok(collectionModel);
    }

    @Operation(deprecated = true, summary = "US213: Get a scheduled flight by its flight number",
               description = "Returns a specific scheduled flight using its generated flight number. Requires ATCC role.")
    @ApiResponses(value = {
        @ApiResponse(responseCode = "200", description = "Scheduled flight returned successfully"),
        @ApiResponse(responseCode = "401", description = "Missing or invalid JWT token"),
        @ApiResponse(responseCode = "403", description = "Insufficient role — ATCC required"),
        @ApiResponse(responseCode = "404", description = "Scheduled flight not found"),
        @ApiResponse(responseCode = "503", description = "Not found on the instances that answered, and every copy of it may be on instances that did not (Retry-After: 10)")
    })
    @PreAuthorize("hasRole('ATCC')")
    @GetMapping("/{flightNumber}")
    public ResponseEntity<ScheduledFlightResponseDTO> getFlightById(
            @PathVariable String flightNumber) {

        FlightLookup lookup = queries.flight(flightNumber);
        // X-Data-Source: "read-model" (CQRS query side), or on the fallback path "local" / "peer:<url>"
        return ResponseEntity.ok()
                .header("X-Data-Source", lookup.source())
                .body(assembler.toModel(lookup.flight()));
    }

    @Operation(deprecated = true, summary = "Bonus: Cancel a scheduled flight",
               description = "Cancels a scheduled flight, freeing up the aircraft for other assignments. Requires ATCC role.")
    @ApiResponses(value = {
        @ApiResponse(responseCode = "200", description = "Flight canceled successfully"),
        @ApiResponse(responseCode = "401", description = "Missing or invalid JWT token"),
        @ApiResponse(responseCode = "403", description = "Insufficient role — ATCC required"),
        @ApiResponse(responseCode = "404", description = "Scheduled flight not found"),
        @ApiResponse(responseCode = "503", description = "Not found on the instances that answered, and every copy of it may be on instances that did not (Retry-After: 10)"),
        @ApiResponse(responseCode = "409", description = "Flight is already canceled or completed")
    })
    @PreAuthorize("hasRole('ATCC')")
    @PatchMapping("/{flightNumber}/cancel")
    public ResponseEntity<ScheduledFlightResponseDTO> cancelFlight(@PathVariable String flightNumber) {
        
        FlightView canceledFlight = commands.handle(new CancelFlightCommand(flightNumber));
        
        return ResponseEntity.ok(assembler.toModel(canceledFlight));
    }

    @Operation(deprecated = true, summary = "Mark a flight as completed (landed)",
               description = "Command: the flight has landed. Only a scheduled flight, and not before its scheduled "
                       + "departure. Publishes flight.completed on the message broker (Aircraft & Maintenance adds the "
                       + "flight hours). Requires ATCC role.")
    @ApiResponses(value = {
        @ApiResponse(responseCode = "200", description = "Flight completed"),
        @ApiResponse(responseCode = "401", description = "Missing or invalid JWT token"),
        @ApiResponse(responseCode = "403", description = "Insufficient role — ATCC required"),
        @ApiResponse(responseCode = "404", description = "Scheduled flight not found"),
        @ApiResponse(responseCode = "503", description = "Not found on the instances that answered, and every copy of it may be on instances that did not (Retry-After: 10)"),
        @ApiResponse(responseCode = "409", description = "Flight is canceled, already completed, or has not departed yet")
    })
    @PreAuthorize("hasRole('ATCC')")
    @PatchMapping("/{flightNumber}/complete")
    public ResponseEntity<ScheduledFlightResponseDTO> completeFlight(@PathVariable String flightNumber) {
        FlightView completed = commands.handle(new CompleteFlightCommand(flightNumber));
        return ResponseEntity.ok(assembler.toModel(completed));
    }


    @Operation(deprecated = true, summary = "Bonus: Get upcoming departures (Departures Board)",
               description = "Retrieves a list of upcoming flights departing from a specific airport within the next N hours. Requires BACKOFFICE_OPERATOR or ATCC role.")
    @ApiResponses(value = {
        @ApiResponse(responseCode = "200", description = "List of departures returned successfully"),
        @ApiResponse(responseCode = "400", description = "Invalid hours window"),
        @ApiResponse(responseCode = "401", description = "Missing or invalid JWT token"),
        @ApiResponse(responseCode = "403", description = "Insufficient role — BACKOFFICE_OPERATOR required")
    })
    @PreAuthorize("hasRole('BACKOFFICE_OPERATOR') or hasRole('ATCC')")
    @GetMapping("/departures/{iata}")
    public ResponseEntity<List<DeparturesBoardResponseDTO>> getUpcomingDepartures(
            @PathVariable String iata,
            @RequestParam(defaultValue = "24") int hours) {

        List<FlightView> upcomingFlights = queries.departures(iata, hours);

        List<DeparturesBoardResponseDTO> board = upcomingFlights.stream()
                .map(f -> new DeparturesBoardResponseDTO(
                        f.flightNumber(),
                        f.scheduledDeparture(),
                        f.destinationIata(),
                        f.aircraftModel(),
                        f.status()
                ))
                .toList();

        return ResponseEntity.ok(board);
    }
}