package pt.isep.sidis.flightops.messaging;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Envelope;
import com.rabbitmq.client.GetResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueInformation;
import org.springframework.amqp.rabbit.core.ChannelCallback;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import pt.isep.sidis.flightops.common.exceptions.ResourceNotFoundException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** With a real broker: SagaIntegrationTest. Here, that no message can be lost. */
class DeadLettersTest {

    private static final String DLQ = "flight.events.dlq";

    private final Channel channel = mock(Channel.class);
    private final RabbitTemplate rabbit = mock(RabbitTemplate.class);
    private final AmqpAdmin admin = mock(AmqpAdmin.class);
    private DeadLetters deadLetters;

    @BeforeEach
    void setUp() {
        when(rabbit.execute(any(ChannelCallback.class))).thenAnswer(call -> {
            try {
                return call.<ChannelCallback<?>>getArgument(0).doInRabbit(channel);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
        when(channel.isOpen()).thenReturn(true);
        when(admin.getQueueInfo("flight.events.here")).thenReturn(new QueueInformation("flight.events.here", 0, 1));
        deadLetters = new DeadLetters(rabbit, admin,
                new MessagingConfig.Settings("e", "dlx", "q", DLQ, 1, 1, 1, 1, 1, 1000, 1000),
                List.of(new Queue(DLQ), new Queue("flight.events.here")));
    }

    private static GetResponse message(long tag, String origin) {
        AMQP.BasicProperties props = new AMQP.BasicProperties.Builder().headers(Map.of("x-death", List.of(
                Map.of("queue", origin, "reason", "rejected", "count", 1L, "routing-keys", List.of("flight.scheduled"))))).build();
        return new GetResponse(new Envelope(tag, false, "dlx", DLQ), props, "{}".getBytes(StandardCharsets.UTF_8), 0);
    }

    @Test
    void inspectingPutsEveryMessageBack() throws Exception {
        when(channel.basicGet(DLQ, false)).thenReturn(message(1, "flight.events.here"), message(2, "flight.events.here"), null);

        assertThat(deadLetters.inspect(DLQ, 10)).extracting(DeadLetters.DeadLetter::reason).containsExactly("rejected", "rejected");

        verify(channel).basicNack(1, false, true);
        verify(channel).basicNack(2, false, true);
        verify(channel, never()).basicAck(anyLong(), anyBoolean());
    }

    @Test
    void aMessageOfAQueueThatIsGoneStays() throws Exception {
        when(channel.basicGet(DLQ, false)).thenReturn(message(1, "flight.events.gone"), message(2, "flight.events.here"), null);

        assertThat(deadLetters.reprocess(DLQ, 10)).isEqualTo(new DeadLetters.Result(DLQ, 1, 1));

        verify(channel).basicPublish(eq("dlx"), eq("flight.events.here"), any(), any());
        verify(channel).basicAck(2, false);
        verify(channel).basicNack(1, false, true);
    }

    @Test
    void aMessageTheBrokerDidNotConfirmStays() throws Exception {
        when(channel.basicGet(DLQ, false)).thenReturn(message(1, "flight.events.here"), (GetResponse) null);
        doThrow(new IOException("nack")).when(channel).waitForConfirmsOrDie(anyLong());

        assertThatThrownBy(() -> deadLetters.reprocess(DLQ, 10)).hasRootCauseMessage("nack");

        verify(channel, never()).basicAck(anyLong(), anyBoolean());
        verify(channel).basicNack(1, false, true);
    }

    @Test
    void onlyTheDeadLetterQueuesOfThisService() throws Exception {
        assertThatThrownBy(() -> deadLetters.inspect("flight.events.here", 10)).isInstanceOf(ResourceNotFoundException.class);
        verify(channel, never()).basicGet(anyString(), anyBoolean());
    }
}
