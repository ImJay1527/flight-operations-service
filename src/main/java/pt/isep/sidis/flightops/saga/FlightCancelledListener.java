package pt.isep.sidis.flightops.saga;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.dao.DataAccessException;
import pt.isep.sidis.flightops.messaging.FlightEvent;

import java.io.IOException;

/**
 * Takes this service's own {@code flight.cancelled} events from {@code saga.sfo.flight-cancelled}, ONE queue shared
 * by every replica, so that {@link SfoOrchestrator#onFlightCancelled} releases what the flight's saga reserved. The
 * event comes from the outbox of the instance that cancelled the flight, so it is sent even if that instance stops
 * right after the cancellation. An event that cannot be read goes to the dead-letter queue; while the saga store is
 * down the event stays in the queue.
 */
public class FlightCancelledListener {

    private static final Logger log = LoggerFactory.getLogger(FlightCancelledListener.class);

    private final SfoOrchestrator orchestrator;
    private final ObjectMapper json;
    private final long pauseMs;

    public FlightCancelledListener(SfoOrchestrator orchestrator, ObjectMapper json, long pauseMs) {
        this.orchestrator = orchestrator;
        this.json = json;
        this.pauseMs = pauseMs;
    }

    @RabbitListener(id = "saga-flight-cancelled", queues = "#{sagaFlightCancelledQueue.name}",
            containerFactory = "requeueingListenerFactory")
    public void on(Message message) {
        FlightEvent event;
        try {
            event = json.readValue(message.getBody(), FlightEvent.class);
        } catch (IOException e) {
            throw new AmqpRejectAndDontRequeueException("flight.cancelled is not valid JSON: " + e.getMessage(), e);
        }
        if (event.flightNumber() == null || event.flightNumber().isBlank()) {
            throw new AmqpRejectAndDontRequeueException("flight.cancelled without flightNumber");
        }
        try {
            orchestrator.onFlightCancelled(event.flightNumber());
        } catch (DataAccessException storeDown) {
            log.warn("Flight {} cancelled, but the saga store does not answer: trying again ({})", event.flightNumber(),
                    storeDown.getMessage());
            pause();
            throw storeDown;   // back to the queue
        }
    }

    /** So that an unavailable store is not asked in a tight loop. */
    private void pause() {
        try {
            Thread.sleep(pauseMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
