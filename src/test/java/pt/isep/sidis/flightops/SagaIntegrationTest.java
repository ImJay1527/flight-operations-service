package pt.isep.sidis.flightops;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The SFO saga end to end: a real RabbitMQ broker, two instances with one saga store, and this test in the place of
 * the other two services. It consumes their command queues and answers as docs/service-contracts.md says; every reply is
 * sent twice, since delivery is at least once. Aircraft & Maintenance refuses CS-TPB, Airports & Routes refuses the
 * route route-mad-opo. Needs Docker (Testcontainers); skipped when it is not running.
 */
@Testcontainers(disabledWithoutDocker = true)
class SagaIntegrationTest {

    @Container
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:3-management");

    private static final TopicExchange EXCHANGE = new TopicExchange("aisafe.events");
    private static final ObjectMapper json = new ObjectMapper();
    private static final RestClient http = RestClient.builder()
            .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
            .build();

    /** Every command the participants handled: "flightNumber action". */
    private static final List<String> commands = new CopyOnWriteArrayList<>();
    /** Two replicas may send the same command at once: like the real services, handled once and answered again. */
    private static final Set<String> handled = ConcurrentHashMap.newKeySet();

    /** The trace of every command: "flightNumber traceId". */
    private static final Set<String> traces = ConcurrentHashMap.newKeySet();

    private static ConfigurableApplicationContext instance1;
    private static ConfigurableApplicationContext instance2;
    private static CachingConnectionFactory connection;
    private static SimpleMessageListenerContainer participants;
    private static String url1;
    private static String url2;
    private static String token;

    @BeforeAll
    static void start() throws IOException {
        connection = new CachingConnectionFactory(RABBIT.getHost(), RABBIT.getAmqpPort());
        connection.setUsername(RABBIT.getAdminUsername());
        connection.setPassword(RABBIT.getAdminPassword());
        startParticipants();

        int port1 = freePort();
        int port2 = freePort();
        url1 = "http://localhost:" + port1;
        url2 = "http://localhost:" + port2;
        String cluster = "instance1=" + url1 + ",instance2=" + url2;
        instance1 = instance("instance1", port1, cluster);
        instance2 = instance("instance2", port2, cluster);
        token = login("atcc");
    }

    private static ConfigurableApplicationContext instance(String profile, int port, String cluster) {
        return new SpringApplicationBuilder(FlightOperationsApplication.class)
                .profiles(profile, "stub", "amqp")
                .run("--server.port=" + port,
                        "--flightops.cluster=" + cluster,
                        "--flightops.saga.db.url=jdbc:h2:mem:saga_integration;DB_CLOSE_DELAY=-1",
                        "--spring.rabbitmq.host=" + RABBIT.getHost(),
                        "--spring.rabbitmq.port=" + RABBIT.getAmqpPort(),
                        "--spring.rabbitmq.username=" + RABBIT.getAdminUsername(),
                        "--spring.rabbitmq.password=" + RABBIT.getAdminPassword(),
                        "--sidis.resilience.health-check-interval-ms=60000");
    }

    /** The other two services: their queues, bound as in the contract, and their answers. */
    private static void startParticipants() {
        RabbitAdmin admin = new RabbitAdmin(connection);
        admin.declareExchange(EXCHANGE);
        for (String step : List.of("t2", "t3")) {
            Queue queue = new Queue("saga.sfo." + step + ".commands", true);
            admin.declareQueue(queue);
            admin.declareBinding(BindingBuilder.bind(queue).to(EXCHANGE).with("saga.sfo." + step + ".command"));
            admin.declareBinding(BindingBuilder.bind(queue).to(EXCHANGE).with("saga.sfo." + step + ".compensate"));
        }
        RabbitTemplate rabbit = new RabbitTemplate(connection);
        participants = new SimpleMessageListenerContainer(connection);
        participants.setQueueNames("saga.sfo.t2.commands", "saga.sfo.t3.commands");
        participants.setMessageListener(message -> answer(rabbit, message));
        participants.start();
    }

    private static void answer(RabbitTemplate rabbit, Message message) {
        try {
            JsonNode command = json.readTree(message.getBody());
            String action = command.get("action").asText();
            if (handled.add(command.get("eventId").asText())) {
                commands.add(command.get("flightNumber").asText() + " " + action);
            }
            String traceparent = message.getMessageProperties().getHeader("traceparent");
            traces.add(command.get("flightNumber").asText() + " " + traceparent.split("-")[1]);
            String result = switch (action) {
                case "ReserveSlot" -> "route-mad-opo".equals(command.get("routeId").asText()) ? "REJECTED" : "RESERVED";
                case "ReserveAircraft" ->
                        "CS-TPB".equals(command.get("aircraftRegistration").asText()) ? "REJECTED" : "RESERVED";
                default -> "RELEASED";
            };
            String step = command.get("step").asText();
            ObjectNode reply = json.createObjectNode()
                    .put("sagaId", command.get("sagaId").asText()).put("eventId", command.get("eventId").asText())
                    .put("step", step).put("result", result).put("reason", "test").put("occurredAt", Instant.now().toString());
            byte[] body = reply.toString().getBytes(StandardCharsets.UTF_8);
            for (int i = 0; i < 2; i++) {
                rabbit.convertAndSend(EXCHANGE.getName(), "saga.sfo." + step.toLowerCase() + ".reply", body);
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stop() {
        if (instance1 != null) instance1.close();
        if (instance2 != null) instance2.close();
        if (participants != null) participants.stop();
        if (connection != null) connection.destroy();
    }

    @Test
    void theSagaSchedulesTheFlightAndItsCancellationGivesBackTheAircraftAndTheSlot() {
        Saga saga = schedule(url1, "route-opo-lis", "CS-TPA", 60);
        awaitState(saga, "SCHEDULED");
        assertThat(flightStatus(saga)).isEqualTo("SCHEDULED");
        assertThat(commandsFor(saga)).containsExactly("ReserveSlot", "ReserveAircraft");

        // cancelled through the other instance, with API v2: the release does not depend on either
        assertThat(patch(url2 + "/api/scheduled-flights/" + saga.flightNumber() + "/cancel")).isEqualTo(200);

        awaitState(saga, "CANCELED");
        assertThat(commandsFor(saga)).containsExactly("ReserveSlot", "ReserveAircraft", "ReleaseAircraft", "ReleaseSlot");
        // one trace for the four commands, the ones sent after the cancellation too
        assertThat(traces.stream().filter(t -> t.startsWith(saga.flightNumber() + " "))).hasSize(1);
    }

    @Test
    void theAircraftRefusedInT3CompensatesTheSlotAndTheFlight() {
        Saga saga = schedule(url2, "route-opo-lis", "CS-TPB", 61);

        awaitState(saga, "REJECTED");
        assertThat(flightStatus(saga)).isEqualTo("REJECTED");
        assertThat(commandsFor(saga)).containsExactly("ReserveSlot", "ReserveAircraft", "ReleaseSlot");
    }

    @Test
    void theRouteRefusedInT2CompensatesTheFlightOnly() {
        Saga saga = schedule(url1, "route-mad-opo", "CS-TPC", 62);

        awaitState(saga, "REJECTED");
        assertThat(flightStatus(saga)).isEqualTo("REJECTED");
        assertThat(commandsFor(saga)).containsExactly("ReserveSlot");
    }

    @Test
    void aReplyThatCannotBeReadIsInspectedAndSentBackByAnAdministrator() {
        new RabbitTemplate(connection).convertAndSend(EXCHANGE.getName(), "saga.sfo.t2.reply",
                "not a reply".getBytes(StandardCharsets.UTF_8));
        String deadLetters = url1 + "/api/v3/admin/dead-letters/saga.sfo.replies.dlq";
        String admin = login("admin");

        await(() -> read(deadLetters, admin).size() == 1);
        JsonNode letter = read(deadLetters, admin).get(0);   // looking at it does not take it out
        assertThat(letter.get("originalQueue").asText()).isEqualTo("saga.sfo.replies");
        assertThat(letter.get("routingKey").asText()).isEqualTo("saga.sfo.t2.reply");
        assertThat(letter.get("payload").asText()).isEqualTo("not a reply");

        // still unreadable, so it is refused again: the second death shows that it went through its queue
        JsonNode result = http.post().uri(deadLetters + "/reprocess")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + admin).retrieve().body(JsonNode.class);
        assertThat(result.get("reprocessed").asInt()).isEqualTo(1);
        await(() -> read(deadLetters, admin).path(0).path("deaths").asInt() == 2);

        assertThat(status(deadLetters, token)).as("atcc").isEqualTo(403);
        assertThat(status(url1 + "/api/v3/admin/dead-letters/saga.sfo.t2.commands", admin)).as("not ours").isEqualTo(404);
    }

    // ---------- helpers ----------

    private static String login(String user) {
        return (String) http.post().uri(url1 + "/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", user, "password", TestSecrets.demoUserPassword())).retrieve().body(Map.class)
                .get("token");
    }

    private static JsonNode read(String url, String bearer) {
        return http.get().uri(url).header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer).retrieve().body(JsonNode.class);
    }

    private static int status(String url, String bearer) {
        return http.get().uri(url).header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer).retrieve().toBodilessEntity()
                .getStatusCode().value();
    }

    private record Saga(String sagaId, String flightNumber) {
    }

    private static Saga schedule(String url, String route, String aircraft, int inDays) {
        OffsetDateTime departure = OffsetDateTime.now(ZoneOffset.UTC).plusDays(inDays).truncatedTo(ChronoUnit.MINUTES);
        ResponseEntity<Map> accepted = http.post().uri(url + "/api/v3/flight-operations")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("routeId", route, "aircraftRegistration", aircraft,
                        "scheduledDeparture", departure.toString(), "scheduledArrival", departure.plusHours(1).toString()))
                .retrieve().toEntity(Map.class);
        assertThat(accepted.getStatusCode().value()).as("%s", accepted.getBody()).isEqualTo(202);
        return new Saga((String) accepted.getBody().get("sagaId"), (String) accepted.getBody().get("flightNumber"));
    }

    private static List<String> commandsFor(Saga saga) {
        return commands.stream().filter(c -> c.startsWith(saga.flightNumber() + " "))
                .map(c -> c.substring(saga.flightNumber().length() + 1)).toList();
    }

    private static String flightStatus(Saga saga) {
        return (String) get(url1 + "/api/v3/flight-operations/" + saga.flightNumber()).get("status");
    }

    /** Asked to the instance that did not start it as well: the saga store is shared. */
    private static void awaitState(Saga saga, String state) {
        await(() -> state.equals(get(url1 + "/api/v3/sagas/" + saga.sagaId()).get("state"))
                && state.equals(get(url2 + "/api/v3/sagas/" + saga.sagaId()).get("state")));
    }

    private static Map<?, ?> get(String url) {
        return http.get().uri(url).header(HttpHeaders.AUTHORIZATION, "Bearer " + token).retrieve().body(Map.class);
    }

    private static int patch(String url) {
        return http.patch().uri(url).header(HttpHeaders.AUTHORIZATION, "Bearer " + token).retrieve()
                .toBodilessEntity().getStatusCode().value();
    }

    private static void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within 30 s; commands: " + commands);
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
