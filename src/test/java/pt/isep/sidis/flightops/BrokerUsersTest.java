package pt.isep.sidis.flightops;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.ShutdownSignalException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowable;
import static pt.isep.sidis.flightops.BrokerWithUsers.PASSWORD;

/**
 * Each service has its own user of the broker, which can use only its own queues and publish only its own messages
 * (k8s/rabbitmq-users.json). This service with its user, dead letters included: SagaIntegrationTest. Needs Docker.
 */
@Testcontainers(disabledWithoutDocker = true)
class BrokerUsersTest {

    private static final String EVENTS = "aisafe.events";
    private static final String DEAD_LETTERS = "aisafe.dlx";

    @Container
    static final RabbitMQContainer RABBIT = BrokerWithUsers.create();

    @FunctionalInterface
    private interface Action {
        void on(Channel channel) throws Exception;
    }

    private static void as(String user, Action action) throws Exception {
        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(RABBIT.getHost());
        factory.setPort(RABBIT.getAmqpPort());
        factory.setUsername(user);
        factory.setPassword(PASSWORD);
        try (Connection connection = factory.newConnection()) {
            action.on(connection.createChannel());
        }
    }

    private static Action publish(String exchange, String routingKey) {
        return channel -> {
            channel.confirmSelect();
            channel.basicPublish(exchange, routingKey, null, new byte[0]);
            channel.waitForConfirmsOrDie(5000);
        };
    }

    private static void assertRefused(String user, Action action) {
        Throwable error = catchThrowable(() -> as(user, action));
        while (error != null && !(error instanceof ShutdownSignalException)) {
            error = error.getCause();
        }
        assertThat(error).as("closed by the broker").isNotNull();
        assertThat(((AMQP.Channel.Close) ((ShutdownSignalException) error).getReason()).getReplyCode())
                .isEqualTo(AMQP.ACCESS_REFUSED);
    }

    /** What each service does when it starts: declares the exchanges and its queues, and binds them. */
    @BeforeAll
    static void everyServiceDeclaresItsQueues() throws Exception {
        declare("flightops", "flight.events.instance1", "flight.events.dlq", "aircraft.#");
        declare("flightops", "saga.sfo.replies", "saga.sfo.replies.dlq", "saga.sfo.t2.reply");
        declare("flightops", "saga.sfo.flight-cancelled", "saga.sfo.flight-cancelled.dlq", "flight.cancelled");
        declare("aircraft", "aircraft.events.instance1", "aircraft.events.dlq", "flight.#");
        declare("aircraft", "saga.sfo.t3.commands", "saga.sfo.t3.dlq", "saga.sfo.t3.command");
        declare("airports", "airports.events.instance1", "airports.events.dlq", "aircraft.#");
        declare("airports", "saga.sfo.t2.commands", "saga.sfo.t2.dlq", "saga.sfo.t2.command");
    }

    private static void declare(String user, String queue, String deadLetterQueue, String routingKey) throws Exception {
        as(user, channel -> {
            channel.exchangeDeclare(EVENTS, "topic", true);
            channel.exchangeDeclare(DEAD_LETTERS, "topic", true);
            channel.queueDeclare(deadLetterQueue, true, false, false, null);
            channel.queueBind(deadLetterQueue, DEAD_LETTERS, deadLetterQueue);
            channel.queueDeclare(queue, true, false, false, Map.of("x-dead-letter-exchange", DEAD_LETTERS,
                    "x-dead-letter-routing-key", deadLetterQueue));
            channel.queueBind(queue, EVENTS, routingKey);
            channel.basicGet(queue, true);
        });
    }

    @ParameterizedTest
    @CsvSource({
            "flightops, flight.scheduled", "flightops, saga.sfo.t2.command", "flightops, saga.sfo.t3.compensate",
            "aircraft, aircraft.status.changed", "aircraft, aircraft.maintenance.completed", "aircraft, saga.sfo.t3.reply",
            "airports, airport.status.changed", "airports, route.deactivated", "airports, saga.sfo.t2.reply"})
    void aServicePublishesItsOwnMessages(String user, String routingKey) {
        assertThatCode(() -> as(user, publish(EVENTS, routingKey))).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @CsvSource({
            "flightops, aircraft.status.changed", "flightops, route.deactivated", "flightops, saga.sfo.t3.reply",
            "aircraft, flight.cancelled", "aircraft, saga.sfo.t2.reply", "aircraft, saga.sfo.t3.command",
            "airports, aircraft.status.changed", "airports, flight.scheduled", "airports, saga.sfo.t3.reply"})
    void aServiceCannotPublishTheMessagesOfAnother(String user, String routingKey) {
        assertRefused(user, publish(EVENTS, routingKey));
    }

    @ParameterizedTest
    @CsvSource({"flightops, saga.sfo.t2.commands", "aircraft, saga.sfo.replies", "airports, aircraft.events.instance1"})
    void aServiceCannotReadOrEmptyTheQueuesOfAnother(String user, String queue) {
        assertRefused(user, channel -> channel.basicGet(queue, false));
        assertRefused(user, channel -> channel.queuePurge(queue));
    }

    @Test
    void theDefaultExchangeReachesEveryQueueSoItIsRefused() {
        assertRefused("flightops", publish("", "saga.sfo.t2.commands"));
        assertRefused("aircraft", publish("", "saga.sfo.replies"));
    }
}
