package pt.isep.sidis.flightops.saga;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;

import java.io.IOException;

/**
 * Takes the participants' replies from {@code saga.sfo.replies}, ONE queue shared by every replica (competing
 * consumers: each reply is handled by one of them). A reply that cannot be read goes to the dead-letter queue.
 * Acknowledged once the saga store has the new state, so a replica that stops while handling one leaves it to
 * another replica (at-least-once; {@link SfoOrchestrator#onReply} drops a reply it has already handled).
 */
public class SagaReplyListener {

    private final SfoOrchestrator orchestrator;
    private final ObjectMapper json;

    public SagaReplyListener(SfoOrchestrator orchestrator, ObjectMapper json) {
        this.orchestrator = orchestrator;
        this.json = json;
    }

    @RabbitListener(id = "saga-replies", queues = "#{sagaRepliesQueue.name}")
    public void on(Message message) {
        SagaReply reply;
        try {
            reply = json.readValue(message.getBody(), SagaReply.class);
        } catch (IOException e) {
            throw new AmqpRejectAndDontRequeueException("Saga reply is not valid JSON: " + e.getMessage(), e);
        }
        if (!reply.isComplete()) {
            throw new AmqpRejectAndDontRequeueException("Saga reply without sagaId, eventId or result");
        }
        orchestrator.onReply(reply);
    }
}
