package pt.isep.sidis.flightops.replication;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.web.client.ResourceAccessException;
import pt.isep.sidis.flightops.api.dto.FlightView;
import pt.isep.sidis.flightops.cluster.Cluster;
import pt.isep.sidis.flightops.cluster.DnsDiscovery;
import pt.isep.sidis.flightops.domain.ScheduledFlight;
import pt.isep.sidis.flightops.common.metrics.FlightOpsMetrics;
import pt.isep.sidis.flightops.peers.PeerClient;
import pt.isep.sidis.flightops.repositories.ScheduledFlightRepository;
import pt.isep.sidis.flightops.resilience.HealthRegistry;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** Rebalancing (Kubernetes, or a changed fixed list): flights this instance no longer holds go to their new holders. */
class ReplicaSyncTest {

    private static final Set<String> PODS = Set.of("flightops-0", "flightops-1", "flightops-2", "flightops-3");

    private final PeerClient peers = mock(PeerClient.class);
    private final ReplicaStore store = mock(ReplicaStore.class);
    private final ScheduledFlightRepository flights = mock(ScheduledFlightRepository.class);
    private final Cluster cluster = new Cluster("flightops-0", List.of(), List.of(), 2,
            new DnsDiscovery("https://flightops-{i}.flightops-peers:8083", 10,
                    host -> PODS.contains(host.substring(0, host.indexOf('.')))), 0);
    private final HealthRegistry healthRegistry = new HealthRegistry(3, 10_000, 60_000,
            new FlightOpsMetrics(new SimpleMeterRegistry()));
    private final ReplicaSync sync = new ReplicaSync(cluster, peers, store, flights, healthRegistry,
            0, 60_000, 0);

    /** An aircraft that flightops-0 holds, or does not hold, with 4 pods. */
    private String aircraft(boolean heldByThisInstance) {
        return IntStream.range(0, 1000).mapToObj(i -> "CS-" + i)
                .filter(reg -> cluster.holdsLocally(reg) == heldByThisInstance)
                .findFirst().orElseThrow();
    }

    private static ScheduledFlight flight(String registration) {
        LocalDateTime departure = LocalDateTime.now().plusDays(3);
        return new ScheduledFlight("OPO-LIS", registration, "A320neo", "OPO", "LIS", 277.0, 2.5,
                departure, departure.plusMinutes(45));
    }

    @Test
    void aFlightThisInstanceNoLongerHoldsIsSentToItsHoldersThenDeleted() {
        ScheduledFlight moved = flight(aircraft(false));
        ScheduledFlight kept = flight(aircraft(true));
        when(flights.findAll()).thenReturn(List.of(moved, kept));

        assertThat(sync.handOff()).isEqualTo(1);

        for (String holder : cluster.replicasOf(moved.getAircraftRegistration())) {
            verify(peers).pushCopy(eq(holder), any(FlightView.class));
        }
        verify(flights).delete(moved);
        verify(flights, never()).delete(kept);
    }

    @Test
    void aFlightIsKeptIfAHolderCannotBeReached() {
        ScheduledFlight moved = flight(aircraft(false));
        when(flights.findAll()).thenReturn(List.of(moved));
        String holder = cluster.replicasOf(moved.getAircraftRegistration()).get(1);
        doThrow(new ResourceAccessException("down")).when(peers).pushCopy(eq(holder), any(FlightView.class));

        assertThat(sync.handOff()).isZero();
        verify(flights, never()).delete(any(ScheduledFlight.class));
    }

    @Test
    void withAFixedListLeftOverCopiesAreHandedOffToo() {
        // instance1 kept copies from when the list had 2 instances (both held everything); a third one was added
        Cluster fixed = new Cluster("instance1", List.of("instance1=https://a:8083", "instance2=https://b:8083",
                "instance3=https://c:8083"), List.of(), 2);
        ScheduledFlight leftOver = flight(IntStream.range(0, 1000).mapToObj(i -> "CS-" + i)
                .filter(reg -> !fixed.holdsLocally(reg)).findFirst().orElseThrow());
        when(flights.findAll()).thenReturn(List.of(leftOver));
        ReplicaSync staticSync = new ReplicaSync(fixed, peers, mock(ReplicaStore.class), flights, healthRegistry,
                0, 60_000, 0);

        staticSync.syncOnce();

        for (String holder : fixed.replicasOf(leftOver.getAircraftRegistration())) {
            verify(peers).pushCopy(eq(holder), any(FlightView.class));
        }
        verify(flights).delete(leftOver);
    }

    @Test
    void whenANewInstanceStartsAnsweringTheHandOffRunsAtOnce() {
        sync.run(null);   // startup catch-up: asks the 3 peers once
        verify(peers, times(3)).copiesFor(anyString(), eq("flightops-0"));

        // flightops-3 (added by the auto-scaler) answers its first health check: no wait for the 60-s run
        healthRegistry.register(PeerClient.PEER_GROUP, "https://flightops-3.flightops-peers:8083").recordSuccess();

        verify(peers, timeout(2000).times(6)).copiesFor(anyString(), eq("flightops-0"));
        verify(flights, timeout(2000).times(2)).findAll();   // and the hand-off ran again
        sync.shutdown();
    }

    @Test
    void aFlightThatAnotherInstanceSendsAtTheSameMomentIsComparedAgain() {
        FlightView first = FlightView.of(flight(aircraft(true)));
        FlightView second = FlightView.of(flight(aircraft(true)));
        when(peers.copiesFor("flightops-1", "flightops-0")).thenReturn(List.of(first, second));
        when(store.apply(first)).thenThrow(new DataIntegrityViolationException("duplicate key")).thenReturn(false);
        when(store.apply(second)).thenReturn(true);

        assertThat(sync.syncOnce()).isEqualTo(1);   // the first is here already, the second is still applied
        verify(store, times(2)).apply(first);
    }

    @Test
    void aCatchUpThatFailsDoesNotStopTheInstance() {
        when(peers.copiesFor(anyString(), anyString())).thenThrow(new IllegalArgumentException("Unknown peer: it just left"));

        assertThatCode(() -> sync.run(null)).doesNotThrowAnyException();
        sync.shutdown();
    }

    @Test
    void aFlightThatChangesDuringTheHandOffStaysHere() {
        ScheduledFlight moved = flight(aircraft(false));
        when(flights.findAll()).thenReturn(List.of(moved));
        doThrow(new OptimisticLockingFailureException("changed")).when(flights).delete(moved);

        assertThat(sync.handOff()).isZero();
    }

    @Test
    void aQueryInstanceNeverAsksForCopies() {
        // asking would even make the others count it as a holder (replicasOf(reg, instance))
        Cluster query = new Cluster("query1", List.of("instance1=https://a:8083", "instance2=https://b:8083"),
                List.of(), 2, null, 0, true);
        new ReplicaSync(query, peers, mock(ReplicaStore.class), flights, healthRegistry, 0, 60_000, 0).run(null);
        verifyNoInteractions(peers, flights);
    }
}
