package pt.isep.sidis.flightops.saga;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;

/**
 * A participant's reply (saga.sfo.t2.reply, saga.sfo.t3.reply). {@code eventId} is the one of the command it
 * answers, which is how a duplicate or a late reply is recognised.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SagaReply(String sagaId, String eventId, String step, String result, String reason,
                        Instant occurredAt) {

    public static final String RESERVED = "RESERVED";
    public static final String REJECTED = "REJECTED";
    public static final String RELEASED = "RELEASED";

    public boolean isComplete() {
        return hasText(sagaId) && hasText(eventId) && hasText(result);
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }
}
