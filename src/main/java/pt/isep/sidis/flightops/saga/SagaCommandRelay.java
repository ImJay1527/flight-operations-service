package pt.isep.sidis.flightops.saga;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import pt.isep.sidis.flightops.messaging.EventRelay;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Sends the saga commands waiting in the saga store ({@link SfoSaga#pendingPayload()}) to the broker, waits for the
 * broker's confirmation (persistent messages) and only then marks them sent. Runs right after a saga change and
 * every {@code relay-interval-ms}, on any replica. Two replicas may send the same command at once: the participants
 * drop the duplicate by its eventId.
 */
public class SagaCommandRelay {

    private static final Logger log = LoggerFactory.getLogger(SagaCommandRelay.class);

    private final SagaStore store;
    private final RabbitTemplate rabbit;
    private final String exchange;
    private final long confirmTimeoutMs;
    private final SagaTracing tracing;
    private final ScheduledExecutorService thread = Executors.newSingleThreadScheduledExecutor(
            r -> new Thread(r, "saga-relay"));
    private final AtomicBoolean wakeUpQueued = new AtomicBoolean();

    public SagaCommandRelay(SagaStore store, RabbitTemplate rabbit, String exchange, long confirmTimeoutMs,
                            long relayIntervalMs, SagaTracing tracing) {
        this.store = store;
        this.rabbit = rabbit;
        this.exchange = exchange;
        this.confirmTimeoutMs = confirmTimeoutMs;
        this.tracing = tracing;
        thread.scheduleWithFixedDelay(this::sendPendingSafely, relayIntervalMs, relayIntervalMs, TimeUnit.MILLISECONDS);
    }

    public void wakeUp() {
        if (wakeUpQueued.compareAndSet(false, true)) {
            thread.execute(() -> {
                wakeUpQueued.set(false);
                sendPendingSafely();
            });
        }
    }

    private void sendPendingSafely() {
        try {
            sendPending();
        } catch (RuntimeException e) {
            log.warn("Saga relay run failed, will retry: {}", e.getMessage());
        }
    }

    void sendPending() {
        List<SfoSaga> batch = store.unsent(50);
        if (batch.isEmpty()) {
            return;
        }
        try {
            rabbit.invoke(channel -> {
                for (SfoSaga saga : batch) {
                    channel.send(exchange, saga.pendingRoutingKey(), message(saga));
                }
                channel.waitForConfirmsOrDie(confirmTimeoutMs);
                return null;
            });
        } catch (AmqpException e) {
            log.debug("Broker unavailable, {} saga command(s) wait: {}", batch.size(), e.getMessage());
            return;
        }
        for (SfoSaga saga : batch) {
            store.markSent(saga.sagaId(), saga.pendingEventId());
            log.debug("Saga {}: {} sent ({})", saga.sagaId(), saga.pendingRoutingKey(), saga.pendingEventId());
        }
        if (batch.size() == 50) {
            wakeUp();
        }
    }

    private Message message(SfoSaga saga) {
        Message message = MessageBuilder.withBody(saga.pendingPayload().getBytes(StandardCharsets.UTF_8))
                .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                .setContentEncoding(StandardCharsets.UTF_8.name())
                .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                .setMessageId(saga.pendingEventId())
                .setCorrelationId(saga.sagaId())
                .setAppId(EventRelay.APP_ID)
                .setHeader("eventId", saga.pendingEventId())
                .setHeader("sagaId", saga.sagaId())
                .build();
        tracing.continueIn(saga, message.getMessageProperties());
        return message;
    }

    @PreDestroy
    void shutdown() {
        thread.shutdownNow();
    }
}
