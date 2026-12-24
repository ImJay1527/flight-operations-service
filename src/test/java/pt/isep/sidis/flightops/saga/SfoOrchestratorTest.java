package pt.isep.sidis.flightops.saga;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpTimeoutException;
import pt.isep.sidis.flightops.clients.AircraftDirectory;
import pt.isep.sidis.flightops.clients.AircraftInfo;
import pt.isep.sidis.flightops.clients.RouteDirectory;
import pt.isep.sidis.flightops.common.exceptions.ServiceUnavailableException;
import pt.isep.sidis.flightops.services.FlightCommandService;
import pt.isep.sidis.flightops.services.ScheduleFlightCommand;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;

/**
 * The SFO saga's orchestrator, step by step: the replies are given to it directly (no broker), the saga store is a
 * real database (in-memory H2), T1 / T4 / the compensation of T1 are mocked.
 */
class SfoOrchestratorTest {

    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule());
    private final FlightCommandService commands = mock(FlightCommandService.class);
    private final AircraftDirectory aircraft = mock(AircraftDirectory.class);
    private final RouteDirectory airportsRoutes = mock(RouteDirectory.class);
    private final SagaCommandRelay relay = mock(SagaCommandRelay.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final LocalDateTime departure = LocalDateTime.of(2027, 1, 15, 10, 0);
    private final LocalDateTime arrival = departure.plusHours(1);

    private SagaStore store;
    private SfoOrchestrator sfo;

    @BeforeEach
    void setUp() {
        store = new SagaStore("jdbc:h2:mem:saga-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        sfo = replica();
        when(aircraft.getAircraft("CS-TPA")).thenReturn(
                new AircraftInfo("CS-TPA", "AVAILABLE", "A320neo", 6300, 24000, 160, "CAT_C", 2100));
    }

    /** Another replica of the service: its own orchestrator, the same saga store. */
    private SfoOrchestrator replica() {
        return new SfoOrchestrator(store, commands, aircraft, airportsRoutes, relay, json,
                new SagaMetrics(meters), SagaTracing.off(), 3_600_000, 30_000, 60_000);
    }

    @AfterEach
    void tearDown() {
        sfo.shutdown();
        store.close();
    }

    private SfoSaga started() {
        return sfo.start("route-opo-lis", "CS-TPA", departure, arrival, "planner");
    }

    private SfoSaga reload(SfoSaga saga) {
        return store.find(saga.sagaId()).orElseThrow();
    }

    private JsonNode command(SfoSaga saga) throws Exception {
        return json.readTree(reload(saga).pendingPayload());
    }

    private void reply(SfoSaga saga, String step, String result) {
        sfo.onReply(new SagaReply(saga.sagaId(), reload(saga).pendingEventId(), step, result, "test", Instant.now()));
    }

    @Test
    void t1BooksThePendingFlightAndT2CarriesTheModelDataSoAirportsNeedsNoCall() throws Exception {
        SfoSaga saga = started();

        verify(commands).handle(argThat((ScheduleFlightCommand c) -> c.pending()
                && c.flightNumber().equals(saga.flightNumber()) && c.aircraftRegistration().equals("CS-TPA")));
        assertThat(reload(saga).state()).isEqualTo(SagaState.AWAITING_T2);
        assertThat(reload(saga).pendingRoutingKey()).isEqualTo(SagaCommand.T2_COMMAND);
        JsonNode t2 = command(saga);
        assertThat(t2.get("action").asText()).isEqualTo("ReserveSlot");
        assertThat(t2.get("sagaId").asText()).isEqualTo(saga.sagaId());
        assertThat(t2.get("routeId").asText()).isEqualTo("route-opo-lis");
        assertThat(t2.get("certificationCategory").asText()).isEqualTo("CAT_C");
        assertThat(t2.get("minRunwayLengthMeters").asInt()).isEqualTo(2100);
        assertThat(t2.get("departure").asText()).isEqualTo("2027-01-15T10:00:00Z");
        assertThat(t2.get("requestedBy").asText()).isEqualTo("planner");
        verify(relay, atLeastOnce()).wakeUp();
    }

    private double count(String metric) {
        return meters.get(metric).counter().count();
    }

    @Test
    void theMetricsCountStartedCompletedAndCompensatedSagas() {
        SfoSaga scheduled = started();
        reply(scheduled, "T2", SagaReply.RESERVED);
        reply(scheduled, "T3", SagaReply.RESERVED);
        SfoSaga rejected = started();
        reply(rejected, "T2", SagaReply.REJECTED);

        assertThat(count("sfo.saga.started")).isEqualTo(2);
        assertThat(count("sfo.saga.completed")).isEqualTo(1);
        assertThat(count("sfo.saga.compensated")).isEqualTo(1);
        assertThat(meters.get("sfo.saga.duration").tag("outcome", "completed").timer().count()).isEqualTo(1);
    }

    @Test
    void aCommandBeingSentByOneReplicaIsSkippedByTheOthers() throws Exception {
        SfoSaga saga = started();
        CountDownLatch sending = new CountDownLatch(1);
        CountDownLatch confirmed = new CountDownLatch(1);
        try (ExecutorService other = Executors.newSingleThreadExecutor()) {
            Future<Integer> first = other.submit(() -> store.sendUnsent(50, batch -> {
                sending.countDown();
                await(confirmed);
            }));
            assertThat(sending.await(5, TimeUnit.SECONDS)).isTrue();

            assertThat(store.sendUnsent(50, batch -> fail("sent twice"))).isZero();

            confirmed.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(1);
        }
        assertThat(reload(saga).pendingSent()).isTrue();
        assertThat(store.sendUnsent(50, batch -> fail("sent again"))).isZero();
    }

    @Test
    void aCommandTheBrokerDidNotConfirmStaysToBeSent() {
        SfoSaga saga = started();

        assertThatThrownBy(() -> store.sendUnsent(50, batch -> {
            throw new AmqpTimeoutException("no confirmation");
        })).isInstanceOf(AmqpTimeoutException.class);

        assertThat(reload(saga).pendingSent()).isFalse();
        assertThat(store.sendUnsent(50, batch -> assertThat(batch).hasSize(1))).isEqualTo(1);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void withAirportsAndRoutesUnavailableNoSagaStarts() {
        when(airportsRoutes.getRoute("route-opo-lis")).thenThrow(new ServiceUnavailableException("circuit open"));

        assertThatThrownBy(this::started).isInstanceOf(ServiceUnavailableException.class);

        verify(commands, never()).handle(any(ScheduleFlightCommand.class));   // no PENDING flight left behind
        verifyNoInteractions(relay);
    }

    @Test
    void successPathT1T2T3T4EndsWithTheFlightScheduled() throws Exception {
        SfoSaga saga = started();
        reply(saga, "T2", SagaReply.RESERVED);

        assertThat(reload(saga).state()).isEqualTo(SagaState.AWAITING_T3);
        JsonNode t3 = command(saga);
        assertThat(t3.get("action").asText()).isEqualTo("ReserveAircraft");
        assertThat(t3.get("aircraftRegistration").asText()).isEqualTo("CS-TPA");

        reply(saga, "T3", SagaReply.RESERVED);

        verify(commands).confirm(saga.flightNumber());
        assertThat(reload(saga).state()).isEqualTo(SagaState.SCHEDULED);
        assertThat(store.history(saga.sagaId())).extracting(SagaStore.SagaLogEntry::state)
                .containsSubsequence("BOOKING_T1", "AWAITING_T2", "AWAITING_T3", "CONFIRMING", "SCHEDULED");
    }

    @Test
    void t3RejectedCompensatesT2ThenT1() throws Exception {
        SfoSaga saga = started();
        reply(saga, "T2", SagaReply.RESERVED);
        String t3EventId = reload(saga).pendingEventId();
        reply(saga, "T3", SagaReply.REJECTED);

        SfoSaga compensating = reload(saga);
        assertThat(compensating.state()).isEqualTo(SagaState.COMPENSATING_T2);
        assertThat(compensating.pendingRoutingKey()).isEqualTo(SagaCommand.T2_COMPENSATE);
        assertThat(command(saga).get("action").asText()).isEqualTo("ReleaseSlot");
        assertThat(compensating.pendingEventId()).isNotEqualTo(t3EventId);   // a compensation is a new command

        reply(saga, "T2", SagaReply.RELEASED);

        verify(commands).reject(saga.flightNumber());
        verify(commands, never()).confirm(any());
        assertThat(reload(saga).state()).isEqualTo(SagaState.REJECTED);
        assertThat(reload(saga).reason()).startsWith("T3 rejected");
    }

    private SfoSaga scheduled() {
        SfoSaga saga = started();
        reply(saga, "T2", SagaReply.RESERVED);
        reply(saga, "T3", SagaReply.RESERVED);
        return saga;
    }

    @Test
    void aCancelledFlightReleasesTheAircraftAndThenTheSlot() throws Exception {
        SfoSaga saga = scheduled();

        sfo.onFlightCancelled(saga.flightNumber());

        assertThat(reload(saga).state()).isEqualTo(SagaState.RELEASING_T3);
        assertThat(reload(saga).pendingRoutingKey()).isEqualTo(SagaCommand.T3_COMPENSATE);
        assertThat(command(saga).get("action").asText()).isEqualTo("ReleaseAircraft");
        assertThat(command(saga).get("aircraftRegistration").asText()).isEqualTo("CS-TPA");

        reply(saga, "T3", SagaReply.RELEASED);

        assertThat(reload(saga).state()).isEqualTo(SagaState.RELEASING_T2);
        assertThat(reload(saga).pendingRoutingKey()).isEqualTo(SagaCommand.T2_COMPENSATE);
        assertThat(command(saga).get("action").asText()).isEqualTo("ReleaseSlot");

        reply(saga, "T2", SagaReply.RELEASED);

        assertThat(reload(saga).state()).isEqualTo(SagaState.CANCELED);
        assertThat(count("sfo.saga.cancelled")).isEqualTo(1);
        assertThat(count("sfo.saga.compensated")).isZero();   // the saga itself had succeeded
        verify(commands, never()).reject(any());
    }

    @Test
    void theCancellationDeliveredTwiceReleasesOnce() {
        SfoSaga saga = scheduled();
        sfo.onFlightCancelled(saga.flightNumber());
        SfoSaga afterFirst = reload(saga);

        sfo.onFlightCancelled(saga.flightNumber());

        assertThat(reload(saga).version()).isEqualTo(afterFirst.version());
        assertThat(reload(saga).pendingEventId()).isEqualTo(afterFirst.pendingEventId());
    }

    @Test
    void aReleaseWithoutReplyIsSentAgain() {
        SfoSaga saga = scheduled();
        sfo.onFlightCancelled(saga.flightNumber());
        store.markSent(saga.sagaId(), reload(saga).pendingEventId());

        sfo.sweep(Instant.now().plusSeconds(31));

        assertThat(reload(saga).pendingSent()).isFalse();
    }

    @Test
    void aFlightCancelledBeforeT4WasSavedIsReleasedToo() {
        SfoSaga saga = started();
        reply(saga, "T2", SagaReply.RESERVED);
        doThrow(new ServiceUnavailableException("answer lost")).when(commands).confirm(any());
        reply(saga, "T3", SagaReply.RESERVED);
        assertThat(reload(saga).state()).isEqualTo(SagaState.CONFIRMING);

        sfo.onFlightCancelled(saga.flightNumber());

        assertThat(reload(saga).state()).isEqualTo(SagaState.RELEASING_T3);
    }

    @Test
    void aCancelledFlightBookedWithoutASagaHasNothingToRelease() {
        sfo.onFlightCancelled("booked-with-v2");

        verifyNoInteractions(relay);
    }

    @Test
    void t2RejectedByRuleR2CompensatesT1Only() {
        SfoSaga saga = started();
        reply(saga, "T2", SagaReply.REJECTED);

        verify(commands).reject(saga.flightNumber());
        assertThat(reload(saga).state()).isEqualTo(SagaState.REJECTED);
        assertThat(reload(saga).pendingRoutingKey()).isNull();   // no ReleaseSlot: T2 reserved nothing
    }

    @Test
    void aDuplicatedReplyChangesNothing() {
        SfoSaga saga = started();
        SagaReply t2 = new SagaReply(saga.sagaId(), reload(saga).pendingEventId(), "T2", SagaReply.RESERVED, null,
                Instant.now());
        sfo.onReply(t2);
        SfoSaga afterFirst = reload(saga);

        sfo.onReply(t2);   // the broker delivers it again

        SfoSaga afterSecond = reload(saga);
        assertThat(afterSecond.state()).isEqualTo(SagaState.AWAITING_T3);
        assertThat(afterSecond.pendingEventId()).isEqualTo(afterFirst.pendingEventId());
        assertThat(afterSecond.version()).isEqualTo(afterFirst.version());
    }

    @Test
    void anotherReplicaContinuesTheSagaFromTheSharedStore() {
        SfoSaga saga = started();
        sfo.shutdown();   // the replica that started it stops

        SfoOrchestrator other = replica();
        try {
            other.onReply(new SagaReply(saga.sagaId(), reload(saga).pendingEventId(), "T2", SagaReply.RESERVED, null,
                    Instant.now()));
            other.onReply(new SagaReply(saga.sagaId(), reload(saga).pendingEventId(), "T3", SagaReply.RESERVED, null,
                    Instant.now()));
        } finally {
            other.shutdown();
        }
        assertThat(reload(saga).state()).isEqualTo(SagaState.SCHEDULED);
    }

    @Test
    void aRefusedT1EndsTheSagaAtOnce() {
        doThrow(new IllegalStateException("The aircraft is already scheduled...")).when(commands).handle(any(ScheduleFlightCommand.class));

        assertThatThrownBy(this::started).isInstanceOf(IllegalStateException.class);

        assertThat(store.count(SagaState.REJECTED)).isEqualTo(1);
        verify(commands, never()).reject(any());
    }

    @Test
    void aT1WithUnknownOutcomeIsCompensatedToBeSafe() {
        doThrow(new ServiceUnavailableException("timeout")).when(commands).handle(any(ScheduleFlightCommand.class));

        assertThatThrownBy(this::started).isInstanceOf(ServiceUnavailableException.class);
        assertThat(store.count(SagaState.REJECTING)).isEqualTo(1);

        sfo.sweep(Instant.now().plusSeconds(5));

        verify(commands).reject(any());
        assertThat(store.count(SagaState.REJECTED)).isEqualTo(1);
    }

    @Test
    void t4IsRetriedUntilItSucceeds() {
        SfoSaga saga = started();
        reply(saga, "T2", SagaReply.RESERVED);
        doThrow(new ServiceUnavailableException("holder down")).doReturn(null).when(commands).confirm(any());

        reply(saga, "T3", SagaReply.RESERVED);
        assertThat(reload(saga).state()).isEqualTo(SagaState.CONFIRMING);

        sfo.sweep(Instant.now().plusSeconds(5));
        assertThat(reload(saga).state()).isEqualTo(SagaState.SCHEDULED);
    }

    @Test
    void aCommandWithoutReplyIsSentAgainWithTheSameEventId() {
        SfoSaga saga = started();
        String eventId = reload(saga).pendingEventId();
        store.markSent(saga.sagaId(), eventId);

        sfo.sweep(Instant.now().plusSeconds(31));

        assertThat(reload(saga).pendingSent()).isFalse();
        assertThat(reload(saga).pendingEventId()).isEqualTo(eventId);
    }

    @Test
    void concurrentChangesOfTheSameSagaAreCaughtByItsVersion() {
        SfoSaga saga = started();
        SfoSaga copyA = reload(saga);
        SfoSaga copyB = reload(saga);
        copyA.moveTo(SagaState.CONFIRMING);
        store.update(copyA, "A");
        copyB.moveTo(SagaState.REJECTING);

        assertThatThrownBy(() -> store.update(copyB, "B"))
                .isInstanceOf(org.springframework.dao.OptimisticLockingFailureException.class);
        assertThat(reload(saga).state()).isEqualTo(SagaState.CONFIRMING);
    }
}
