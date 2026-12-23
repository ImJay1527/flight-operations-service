package pt.isep.sidis.flightops.saga;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import pt.isep.sidis.flightops.clients.AircraftDirectory;
import pt.isep.sidis.flightops.clients.RouteDirectory;
import pt.isep.sidis.flightops.messaging.MessagingConfig;
import pt.isep.sidis.flightops.services.FlightCommandService;

/**
 * The SFO saga (WP1 a): on every command replica when messaging is on, never on a query instance. Broker topology,
 * on the system's exchange (docs/service-contracts.md "SFO Saga"):
 * <pre>
 *   aisafe.events --saga.sfo.t2.reply--> saga.sfo.replies   one queue for all replicas (competing consumers)
 *                 --saga.sfo.t3.reply--/
 *   aisafe.dlx    --saga.sfo.replies.dlq--> saga.sfo.replies.dlq   replies that cannot be handled
 * </pre>
 * The commands go to the participants' own queues (saga.sfo.t2.commands, saga.sfo.t3.commands), which they declare.
 */
@Configuration
@ConditionalOnExpression("${flightops.messaging.enabled:false} and !${flightops.query-only:false}")
public class SagaConfig {

    public static final String REPLIES_QUEUE = "saga.sfo.replies";
    public static final String REPLIES_DLQ = "saga.sfo.replies.dlq";

    @Bean
    SagaStore sagaStore(@Value("${flightops.saga.db.url}") String url,
                        @Value("${flightops.saga.db.username}") String username,
                        @Value("${flightops.saga.db.password}") String password) {
        return new SagaStore(url, username, password);
    }

    @Bean
    SagaCommandRelay sagaCommandRelay(SagaStore store, RabbitTemplate rabbit, MessagingConfig.Settings settings,
                                      @Value("${flightops.saga.relay-interval-ms:1000}") long relayIntervalMs) {
        return new SagaCommandRelay(store, rabbit, settings.exchange(), settings.confirmTimeoutMs(), relayIntervalMs);
    }

    @Bean
    SagaMetrics sagaMetrics(MeterRegistry registry) {
        return new SagaMetrics(registry);
    }

    @Bean
    SfoOrchestrator sfoOrchestrator(SagaStore store, FlightCommandService commands, AircraftDirectory aircraft,
                                    @Qualifier(RouteDirectory.REMOTE) RouteDirectory airportsRoutes,
                                    SagaCommandRelay relay, ObjectMapper json, SagaMetrics metrics,
                                    @Value("${flightops.saga.sweep-interval-ms:5000}") long sweepIntervalMs,
                                    @Value("${flightops.saga.resend-after-ms:30000}") long resendAfterMs,
                                    @Value("${flightops.saga.t1-timeout-ms:60000}") long t1TimeoutMs) {
        return new SfoOrchestrator(store, commands, aircraft, airportsRoutes, relay, json, metrics, sweepIntervalMs,
                resendAfterMs, t1TimeoutMs);
    }

    @Bean
    SagaReplyListener sagaReplyListener(SfoOrchestrator orchestrator, ObjectMapper json) {
        return new SagaReplyListener(orchestrator, json);
    }

    @Bean
    Queue sagaRepliesQueue(MessagingConfig.Settings settings) {
        return QueueBuilder.durable(REPLIES_QUEUE)
                .deadLetterExchange(settings.deadLetterExchange())
                .deadLetterRoutingKey(REPLIES_DLQ)
                .build();
    }

    @Bean
    Queue sagaRepliesDeadLetterQueue() {
        return QueueBuilder.durable(REPLIES_DLQ).build();
    }

    @Bean
    Binding sagaT2RepliesBinding(Queue sagaRepliesQueue, TopicExchange eventsExchange) {
        return BindingBuilder.bind(sagaRepliesQueue).to(eventsExchange).with(SagaCommand.T2_REPLY);
    }

    @Bean
    Binding sagaT3RepliesBinding(Queue sagaRepliesQueue, TopicExchange eventsExchange) {
        return BindingBuilder.bind(sagaRepliesQueue).to(eventsExchange).with(SagaCommand.T3_REPLY);
    }

    @Bean
    Binding sagaRepliesDeadLetterBinding(Queue sagaRepliesDeadLetterQueue, TopicExchange deadLetterExchange) {
        return BindingBuilder.bind(sagaRepliesDeadLetterQueue).to(deadLetterExchange).with(REPLIES_DLQ);
    }
}
