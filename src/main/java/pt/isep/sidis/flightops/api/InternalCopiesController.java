package pt.isep.sidis.flightops.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import pt.isep.sidis.flightops.clients.LocalAircraftCopy;
import pt.isep.sidis.flightops.clients.LocalRouteCopy;
import pt.isep.sidis.flightops.clients.ReferenceCopies;

/** The copies of the other services' data, for an instance that doesn't have them yet (role SERVICE). */
@RestController
@RequestMapping("/internal/copies")
@ConditionalOnProperty(name = "flightops.messaging.enabled", havingValue = "true")
@Tag(name = "Internal (instance-to-instance)", description = "Local-data endpoints used by the other instances. Role SERVICE only.")
public class InternalCopiesController {

    private final LocalAircraftCopy aircraft;
    private final LocalRouteCopy routes;

    public InternalCopiesController(LocalAircraftCopy aircraft, LocalRouteCopy routes) {
        this.aircraft = aircraft;
        this.routes = routes;
    }

    @Operation(summary = "This instance's copies of aircraft, airports and routes")
    @GetMapping
    public ReferenceCopies copies() {
        return new ReferenceCopies(aircraft.all(), routes.allAirports(), routes.allRoutes());
    }
}
