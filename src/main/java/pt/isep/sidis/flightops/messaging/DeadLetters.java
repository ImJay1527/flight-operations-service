package pt.isep.sidis.flightops.messaging;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.GetResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import pt.isep.sidis.flightops.common.exceptions.ResourceNotFoundException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/**
 * The messages this service could not process (Assignment 3, WP3): look at them, and send them back once the cause is
 * fixed (procedure: docs/operations.md). RabbitMQ's {@code x-death} header names the queue each one came from, and it
 * goes back to that queue only, not to every instance. A message leaves the dead-letter queue only after the broker
 * confirmed its copy, so a failure in between can repeat it (the consumers are idempotent) but not lose it.
 */
@Component
@ConditionalOnProperty(name = "flightops.messaging.enabled", havingValue = "true")
public class DeadLetters {

    private static final Logger log = LoggerFactory.getLogger(DeadLetters.class);

    private final RabbitTemplate rabbit;
    private final AmqpAdmin admin;
    private final String exchange;
    private final long confirmTimeoutMs;
    private final Set<String> queues;

    public DeadLetters(RabbitTemplate rabbit, AmqpAdmin admin, MessagingConfig.Settings settings, List<Queue> declared) {
        this.rabbit = rabbit;
        this.admin = admin;
        this.exchange = settings.deadLetterExchange();
        this.confirmTimeoutMs = settings.confirmTimeoutMs();
        this.queues = declared.stream().map(Queue::getName).filter(name -> name.endsWith(".dlq"))
                .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * @param originalQueue where it failed
     * @param reason        rejected (processing failed), expired or maxlen
     * @param deaths        how many times it ended here
     */
    public record DeadLetter(String messageId, String originalQueue, String routingKey, String reason, long deaths,
                             String payload) {
    }

    /** @param left messages kept in the dead-letter queue: the queue they came from does not exist any more */
    public record Result(String queue, int reprocessed, int left) {
    }

    /** Up to {@code limit} messages; they all stay in the queue. */
    public List<DeadLetter> inspect(String queue, int limit) {
        known(queue);
        return rabbit.execute(channel -> {
            List<DeadLetter> found = new ArrayList<>();
            List<Long> tags = new ArrayList<>();
            try {
                GetResponse message;
                while (found.size() < limit && (message = channel.basicGet(queue, false)) != null) {
                    tags.add(message.getEnvelope().getDeliveryTag());
                    found.add(describe(message));
                }
            } finally {
                putBack(channel, tags);
            }
            return found;
        });
    }

    /** Sends up to {@code limit} messages back to the queues they came from. */
    public Result reprocess(String queue, int limit) {
        known(queue);
        return rabbit.execute(channel -> {
            channel.confirmSelect();
            int sent = 0;
            List<Long> kept = new ArrayList<>();
            try {
                GetResponse message;
                while (sent + kept.size() < limit && (message = channel.basicGet(queue, false)) != null) {
                    long tag = message.getEnvelope().getDeliveryTag();
                    kept.add(tag);   // until the broker has the copy
                    String origin = describe(message).originalQueue();
                    // the queue of an instance removed for good is gone: the broker would drop the message
                    if (origin == null || admin.getQueueInfo(origin) == null) {
                        continue;
                    }
                    publish(channel, origin, message);
                    channel.basicAck(tag, false);
                    kept.remove(Long.valueOf(tag));
                    sent++;
                }
            } finally {
                putBack(channel, kept);
            }
            log.info("Dead letters of {}: {} sent back, {} left", queue, sent, kept.size());
            return new Result(queue, sent, kept.size());
        });
    }

    /**
     * Through the dead-letter exchange, with the queue's name as routing key. Not through the default exchange: it
     * reaches every queue of the system, so this service's user may not use it (k8s/rabbitmq-users.json).
     */
    private void publish(Channel channel, String origin, GetResponse message) throws IOException {
        admin.declareBinding(new Binding(origin, Binding.DestinationType.QUEUE, exchange, origin, null));
        channel.basicPublish(exchange, origin, message.getProps(), message.getBody());
        try {
            channel.waitForConfirmsOrDie(confirmTimeoutMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for the broker", e);
        } catch (TimeoutException e) {
            throw new IOException("The broker did not confirm the message", e);
        }
    }

    private void putBack(Channel channel, List<Long> tags) throws IOException {
        for (long tag : tags) {
            if (channel.isOpen()) {   // a closed channel gives them all back by itself
                channel.basicNack(tag, false, true);
            }
        }
    }

    private void known(String queue) {
        if (!queues.contains(queue)) {
            throw new ResourceNotFoundException("Not a dead-letter queue of this service: " + queue
                    + " (they are " + String.join(", ", queues.stream().sorted().toList()) + ")");
        }
    }

    private static DeadLetter describe(GetResponse message) {
        AMQP.BasicProperties props = message.getProps();
        Map<?, ?> death = props.getHeaders() != null && props.getHeaders().get("x-death") instanceof List<?> deaths
                && !deaths.isEmpty() && deaths.get(0) instanceof Map<?, ?> last ? last : Map.of();
        String routingKey = death.get("routing-keys") instanceof List<?> keys && !keys.isEmpty() ? text(keys.get(0)) : null;
        return new DeadLetter(props.getMessageId(), text(death.get("queue")), routingKey, text(death.get("reason")),
                death.get("count") instanceof Number n ? n.longValue() : 0,
                new String(message.getBody(), StandardCharsets.UTF_8));
    }

    private static String text(Object value) {
        return value == null ? null : value.toString();
    }
}
