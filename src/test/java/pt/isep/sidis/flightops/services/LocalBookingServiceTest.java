package pt.isep.sidis.flightops.services;

import org.springframework.context.ApplicationEventPublisher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import pt.isep.sidis.flightops.api.dto.FlightView;
import pt.isep.sidis.flightops.clients.*;
import pt.isep.sidis.flightops.domain.ScheduledFlight;
import pt.isep.sidis.flightops.events.FlightChanged;
import pt.isep.sidis.flightops.replication.ReplicationOutbox;
import pt.isep.sidis.flightops.repositories.ScheduledFlightRepository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** The scheduling rules and local changes, on the instance that makes them (LocalBookingService). */
@ExtendWith(MockitoExtension.class)
class LocalBookingServiceTest {

    @Mock ScheduledFlightRepository repository;
    @Mock AircraftDirectory aircraftClient;
    @Mock RouteDirectory airportsRoutesClient;
    @Mock FlightQueryService flightQueryService;
    @Mock AircraftBookingLocks aircraftBookingLocks;
    @Mock ReplicationOutbox replicationOutbox;
    @Mock ApplicationEventPublisher events;

    @InjectMocks LocalBookingService service;

    private final LocalDateTime dep = LocalDateTime.now().plusDays(3);
    private final LocalDateTime arr = dep.plusMinutes(45);

    private RouteInfo route;
    private AircraftInfo aircraft;

    @BeforeEach
    void setUp() {
        AirportInfo opo = new AirportInfo("OPO", "OPERATIONAL", List.of("A320neo"));
        AirportInfo lis = new AirportInfo("LIS", "OPERATIONAL", List.of("A320neo"));
        route = new RouteInfo("route-opo-lis", "ACTIVE", 277.0, 350.0, 100, opo, lis);
        aircraft = new AircraftInfo("CS-TPA", "AVAILABLE", "A320neo", 6300.0, 24000.0, 160);
    }

    @Test
    void schedulesFlightWithSnapshotOfRemoteData() {
        when(airportsRoutesClient.getRoute("route-opo-lis")).thenReturn(route);
        when(aircraftClient.getAircraft("CS-TPA")).thenReturn(aircraft);
        when(repository.findOverlappingFlightsWithLock(eq("CS-TPA"), any(), any())).thenReturn(List.of());
        when(flightQueryService.activeOnPeers("CS-TPA")).thenReturn(List.of());
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        FlightView result = service.book(new ScheduleFlightCommand("route-opo-lis", "CS-TPA", dep, arr));

        assertThat(result.originIata()).isEqualTo("OPO");
        assertThat(result.destinationIata()).isEqualTo("LIS");
        assertThat(result.aircraftModel()).isEqualTo("A320neo");
        assertThat(result.fuelBurnRate()).isEqualTo(24000.0 / 6300.0);
        assertThat(result.status()).isEqualTo("SCHEDULED");
        assertThat(result.revision()).isEqualTo(1);
    }

    @Test
    void newBookingIsQueuedForItsOtherCopies() {
        when(airportsRoutesClient.getRoute("route-opo-lis")).thenReturn(route);
        when(aircraftClient.getAircraft("CS-TPA")).thenReturn(aircraft);
        when(repository.findOverlappingFlightsWithLock(eq("CS-TPA"), any(), any())).thenReturn(List.of());
        when(flightQueryService.activeOnPeers("CS-TPA")).thenReturn(List.of());
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        FlightView result = service.book(new ScheduleFlightCommand("route-opo-lis", "CS-TPA", dep, arr));

        verify(replicationOutbox).flightChanged(argThat(f -> f.getFlightNumber().equals(result.flightNumber())));
    }

    @Test
    void cancelRaisesTheRevisionAndIsQueuedForTheOtherCopies() {
        ScheduledFlight f = new ScheduledFlight("r", "CS-TPA", "A320neo", "OPO", "LIS", 277.0, 3.8, dep, arr);
        when(repository.findById(f.getFlightNumber())).thenReturn(Optional.of(f));
        when(repository.save(f)).thenReturn(f);

        FlightView result = service.cancel(f.getFlightNumber());

        assertThat(result.status()).isEqualTo("CANCELED");
        assertThat(result.revision()).isEqualTo(2);
        verify(replicationOutbox).flightChanged(f);
    }

    @Test
    void completeAfterArrivalRaisesTheRevisionAndIsAnnouncedAsMadeHere() {
        LocalDateTime departed = LocalDateTime.now().minusHours(3);
        ScheduledFlight f = new ScheduledFlight("r", "CS-TPA", "A320neo", "OPO", "LIS", 277.0, 3.8,
                departed, departed.plusMinutes(90));
        when(repository.findById(f.getFlightNumber())).thenReturn(Optional.of(f));
        when(repository.save(f)).thenReturn(f);

        FlightView result = service.complete(f.getFlightNumber());

        assertThat(result.status()).isEqualTo("COMPLETED");
        assertThat(result.revision()).isEqualTo(2);
        verify(replicationOutbox).flightChanged(f);
        verify(events).publishEvent(FlightChanged.madeHere(result));   // goes to the broker (messaging)
    }

    @Test
    void completeBeforeDepartureIsRefused() {
        ScheduledFlight f = new ScheduledFlight("r", "CS-TPA", "A320neo", "OPO", "LIS", 277.0, 3.8, dep, arr);
        when(repository.findById(f.getFlightNumber())).thenReturn(Optional.of(f));

        assertThatThrownBy(() -> service.complete(f.getFlightNumber()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("before its scheduled departure");
    }

    @Test
    void completedOrCanceledFlightCannotBeCompletedOrCanceledAgain() {
        LocalDateTime departed = LocalDateTime.now().minusHours(3);
        ScheduledFlight completed = new ScheduledFlight("r", "CS-TPA", "A320neo", "OPO", "LIS", 277.0, 3.8,
                departed, departed.plusMinutes(90));
        completed.complete(LocalDateTime.now());
        ScheduledFlight canceled = new ScheduledFlight("r", "CS-TPA", "A320neo", "OPO", "LIS", 277.0, 3.8,
                departed, departed.plusMinutes(90));
        canceled.cancel();

        assertThatThrownBy(() -> completed.complete(LocalDateTime.now())).hasMessageContaining("already completed");
        assertThatThrownBy(completed::cancel).hasMessageContaining("Cannot cancel a completed flight");
        assertThatThrownBy(() -> canceled.complete(LocalDateTime.now())).hasMessageContaining("canceled flight");
        assertThat(completed.durationHours()).isEqualTo(1.5);
    }

    @Test
    void cancelOfAFlightNotHereReturnsNull() {
        when(repository.findById("elsewhere")).thenReturn(Optional.empty());

        assertThat(service.cancel("elsewhere")).isNull();
        verifyNoInteractions(replicationOutbox);
    }

    @Test
    void rejectsAircraftThatIsNotAvailable() {
        when(airportsRoutesClient.getRoute(any())).thenReturn(route);
        when(aircraftClient.getAircraft(any())).thenReturn(
                new AircraftInfo("CS-TPA", "UNDER_MAINTENANCE", "A320neo", 6300.0, 24000.0, 160));

        assertThatThrownBy(() -> service.book(new ScheduleFlightCommand("route-opo-lis", "CS-TPA", dep, arr)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("UNDER_MAINTENANCE");
        verify(repository, never()).save(any());
    }

    @Test
    void rejectsAirportNotCertifiedForModel() {
        AirportInfo lis = new AirportInfo("LIS", "OPERATIONAL", List.of("737 MAX"));
        when(airportsRoutesClient.getRoute(any())).thenReturn(
                new RouteInfo("route-opo-lis", "ACTIVE", 277.0, 350.0, 100, route.origin(), lis));
        when(aircraftClient.getAircraft(any())).thenReturn(aircraft);

        assertThatThrownBy(() -> service.book(new ScheduleFlightCommand("route-opo-lis", "CS-TPA", dep, arr)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("destination airport (LIS)");
    }

    @Test
    void rejectsOverlapWithFlightStoredOnAnotherReplica() {
        when(airportsRoutesClient.getRoute(any())).thenReturn(route);
        when(aircraftClient.getAircraft(any())).thenReturn(aircraft);
        when(repository.findOverlappingFlightsWithLock(any(), any(), any())).thenReturn(List.of());
        FlightView onPeer = new FlightView("F-1", "route-lis-mad", "CS-TPA", "A320neo", "LIS", "MAD",
                502.0, 3.8, dep.plusMinutes(10), dep.plusMinutes(90), "SCHEDULED");
        when(flightQueryService.activeOnPeers("CS-TPA")).thenReturn(List.of(onPeer));

        assertThatThrownBy(() -> service.book(new ScheduleFlightCommand("route-opo-lis", "CS-TPA", dep, arr)))
                .isInstanceOf(IllegalStateException.class);
        verify(repository, never()).save(any());
    }

    // ---------------------------------------------------------------- SFO saga: T1, T4 and the compensation of T1

    @Test
    void sagaStepT1CreatesAPendingFlightWithTheNumberTheSagaChose() {
        when(airportsRoutesClient.getRoute("route-opo-lis")).thenReturn(route);
        when(aircraftClient.getAircraft("CS-TPA")).thenReturn(aircraft);
        when(repository.findById("FL-SAGA-1")).thenReturn(Optional.empty());
        when(repository.findOverlappingFlightsWithLock(eq("CS-TPA"), any(), any())).thenReturn(List.of());
        when(flightQueryService.activeOnPeers("CS-TPA")).thenReturn(List.of());
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        FlightView result = service.book(new ScheduleFlightCommand("route-opo-lis", "CS-TPA", dep, arr, "FL-SAGA-1", true));

        assertThat(result.flightNumber()).isEqualTo("FL-SAGA-1");
        assertThat(result.status()).isEqualTo("PENDING");
    }

    @Test
    void sagaStepT1RunAgainBooksNothingTwice() {
        ScheduledFlight booked = new ScheduledFlight("FL-SAGA-1", "route-opo-lis", "CS-TPA", "A320neo", "OPO", "LIS",
                277.0, 3.8, dep, arr);
        booked.holdForSaga();
        when(repository.findById("FL-SAGA-1")).thenReturn(Optional.of(booked));

        FlightView result = service.book(new ScheduleFlightCommand("route-opo-lis", "CS-TPA", dep, arr, "FL-SAGA-1", true));

        assertThat(result.status()).isEqualTo("PENDING");
        verify(repository, never()).save(any());
        verifyNoInteractions(replicationOutbox);
    }

    @Test
    void aPendingFlightBlocksAnOverlappingBookingOfTheSameAircraft() {
        ScheduledFlight pending = new ScheduledFlight("route-opo-lis", "CS-TPA", "A320neo", "OPO", "LIS", 277.0, 3.8, dep, arr);
        pending.holdForSaga();
        when(airportsRoutesClient.getRoute("route-opo-lis")).thenReturn(route);
        when(aircraftClient.getAircraft("CS-TPA")).thenReturn(aircraft);
        when(repository.findOverlappingFlightsWithLock(eq("CS-TPA"), any(), any())).thenReturn(List.of(pending));

        assertThatThrownBy(() -> service.book(new ScheduleFlightCommand("route-opo-lis", "CS-TPA", dep, arr)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void sagaStepT4ConfirmsOnceAndRepeatingItChangesNothing() {
        ScheduledFlight f = new ScheduledFlight("r", "CS-TPA", "A320neo", "OPO", "LIS", 277.0, 3.8, dep, arr);
        f.holdForSaga();
        when(repository.findById(f.getFlightNumber())).thenReturn(Optional.of(f));
        when(repository.save(f)).thenReturn(f);

        assertThat(service.confirm(f.getFlightNumber()).status()).isEqualTo("SCHEDULED");
        assertThat(service.confirm(f.getFlightNumber()).revision()).isEqualTo(2);
        verify(replicationOutbox, times(1)).flightChanged(f);
    }

    @Test
    void compensationOfT1RejectsThePendingFlightOnce() {
        ScheduledFlight f = new ScheduledFlight("r", "CS-TPA", "A320neo", "OPO", "LIS", 277.0, 3.8, dep, arr);
        f.holdForSaga();
        when(repository.findById(f.getFlightNumber())).thenReturn(Optional.of(f));
        when(repository.save(f)).thenReturn(f);

        assertThat(service.reject(f.getFlightNumber()).status()).isEqualTo("REJECTED");
        assertThat(service.reject(f.getFlightNumber()).status()).isEqualTo("REJECTED");
        verify(replicationOutbox, times(1)).flightChanged(f);
    }

    @Test
    void aScheduledFlightCannotBeRejectedNorAPendingOneCancelled() {
        ScheduledFlight scheduled = new ScheduledFlight("r", "CS-TPA", "A320neo", "OPO", "LIS", 277.0, 3.8, dep, arr);
        ScheduledFlight pending = new ScheduledFlight("r", "CS-TPA", "A320neo", "OPO", "LIS", 277.0, 3.8, dep, arr);
        pending.holdForSaga();

        assertThatThrownBy(scheduled::reject).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(pending::cancel).isInstanceOf(IllegalStateException.class);
    }
}
