package pt.isep.sidis.flightops.contracts;

import au.com.dius.pact.consumer.MessagePactBuilder;
import au.com.dius.pact.consumer.dsl.LambdaDsl;
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt;
import au.com.dius.pact.consumer.junit5.PactTestFor;
import au.com.dius.pact.consumer.junit5.ProviderType;
import au.com.dius.pact.core.model.PactSpecVersion;
import au.com.dius.pact.core.model.annotations.Pact;
import au.com.dius.pact.core.model.annotations.PactDirectory;
import au.com.dius.pact.core.model.messaging.Message;
import au.com.dius.pact.core.model.messaging.MessagePact;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.core.MessageProperties;
import pt.isep.sidis.flightops.saga.SagaReply;
import pt.isep.sidis.flightops.saga.SagaReplyListener;
import pt.isep.sidis.flightops.saga.SfoOrchestrator;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * Consumer-driven message contract (Pact) of variant D0: the replies of Aircraft &amp; Maintenance in step T3 of the SFO
 * saga. Each message goes through the real listener of the replies queue. Writes
 * {@code pacts/flight-operations-service-aircraft-maintenance-service.json}, which that service verifies in its build.
 */
@ExtendWith(PactConsumerTestExt.class)
@PactTestFor(providerName = "aircraft-maintenance-service", providerType = ProviderType.ASYNCH,
        pactVersion = PactSpecVersion.V3)
@PactDirectory("pacts")
class SfoT3ReplyPactTest {

    private static final String CONSUMER = "flight-operations-service";

    private static MessagePact reply(MessagePactBuilder pact, String description, String result, String reason) {
        return pact.expectsToReceive(description)
                .withMetadata(Map.of("contentType", "application/json"))
                .withContent(LambdaDsl.newJsonBody(body -> {
                    body.stringType("sagaId", "saga-1234");
                    body.stringType("eventId", "evt-t3-1");
                    body.stringValue("step", "T3");
                    body.stringValue("result", result);
                    body.stringType("reason", reason);
                    body.stringMatcher("occurredAt", "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?Z",
                            "2026-12-22T09:00:02Z");
                }).build())
                .toPact();
    }

    /** What the orchestrator is given when this message arrives. */
    private static SagaReply received(List<Message> messages) {
        SfoOrchestrator orchestrator = mock(SfoOrchestrator.class);
        SagaReplyListener listener = new SagaReplyListener(orchestrator,
                new ObjectMapper().registerModule(new JavaTimeModule()));

        listener.on(new org.springframework.amqp.core.Message(messages.get(0).contentsAsBytes(), new MessageProperties()));

        ArgumentCaptor<SagaReply> reply = ArgumentCaptor.forClass(SagaReply.class);
        verify(orchestrator).onReply(reply.capture());
        assertThat(reply.getValue().sagaId()).isEqualTo("saga-1234");
        assertThat(reply.getValue().eventId()).isEqualTo("evt-t3-1");
        assertThat(reply.getValue().occurredAt()).isNotNull();
        return reply.getValue();
    }

    @Pact(consumer = CONSUMER)
    MessagePact reserved(MessagePactBuilder pact) {
        return reply(pact, "an SFO T3 aircraft reservation RESERVED reply", "RESERVED",
                "Aircraft reserved for flight window");
    }

    @Test
    @PactTestFor(pactMethod = "reserved")
    void aReservedAircraftLetsTheSagaGoOn(List<Message> messages) {
        assertThat(received(messages).result()).isEqualTo(SagaReply.RESERVED);
    }

    @Pact(consumer = CONSUMER)
    MessagePact rejected(MessagePactBuilder pact) {
        return reply(pact, "an SFO T3 aircraft reservation REJECTED reply", "REJECTED",
                "Turnaround of 38 minutes not respected");
    }

    @Test
    @PactTestFor(pactMethod = "rejected")
    void aRejectedAircraftComesWithItsReason(List<Message> messages) {
        SagaReply reply = received(messages);

        assertThat(reply.result()).isEqualTo(SagaReply.REJECTED);
        assertThat(reply.reason()).isNotBlank();
    }

    @Pact(consumer = CONSUMER)
    MessagePact released(MessagePactBuilder pact) {
        return reply(pact, "an SFO T3 aircraft compensation RELEASED reply", "RELEASED", "Aircraft reservation released");
    }

    @Test
    @PactTestFor(pactMethod = "released")
    void aReleasedAircraftIsConfirmed(List<Message> messages) {
        assertThat(received(messages).result()).isEqualTo(SagaReply.RELEASED);
    }
}
