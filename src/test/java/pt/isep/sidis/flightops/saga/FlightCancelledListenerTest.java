package pt.isep.sidis.flightops.saga;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.dao.DataAccessResourceFailureException;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class FlightCancelledListenerTest {

    private final SfoOrchestrator sfo = mock(SfoOrchestrator.class);
    private final FlightCancelledListener listener = new FlightCancelledListener(sfo,
            new ObjectMapper().registerModule(new JavaTimeModule()), 1);

    private static Message message(String body) {
        return new Message(body.getBytes(StandardCharsets.UTF_8), new MessageProperties());
    }

    @Test
    void theCancelledFlightsReservationsAreReleased() {
        listener.on(message("{\"flightNumber\":\"F-1\",\"status\":\"CANCELED\",\"aNewField\":1}"));

        verify(sfo).onFlightCancelled("F-1");
    }

    @Test
    void anEventThatCannotBeReadGoesToTheDeadLetterQueue() {
        assertThatThrownBy(() -> listener.on(message("not json"))).isInstanceOf(AmqpRejectAndDontRequeueException.class);
        assertThatThrownBy(() -> listener.on(message("{}"))).isInstanceOf(AmqpRejectAndDontRequeueException.class);
        verifyNoInteractions(sfo);
    }

    @Test
    void whileTheSagaStoreIsDownTheEventGoesBackToTheQueue() {
        doThrow(new DataAccessResourceFailureException("down")).when(sfo).onFlightCancelled("F-1");

        assertThatThrownBy(() -> listener.on(message("{\"flightNumber\":\"F-1\"}")))
                .isInstanceOf(DataAccessResourceFailureException.class);   // not a reject: it is requeued
    }
}
