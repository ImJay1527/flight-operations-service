package pt.isep.sidis.flightops.saga;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * A command of the SFO saga to a participant, as JSON (docs/service-contracts.md, "SFO Saga"). Every command has a
 * new {@code eventId}, compensations too, so the participants can drop a duplicate delivery.
 */
public record SagaCommand(String eventId, String routingKey, String payload) {

    public static final String T2_COMMAND = "saga.sfo.t2.command";
    public static final String T2_COMPENSATE = "saga.sfo.t2.compensate";
    public static final String T2_REPLY = "saga.sfo.t2.reply";
    public static final String T3_COMMAND = "saga.sfo.t3.command";
    public static final String T3_COMPENSATE = "saga.sfo.t3.compensate";
    public static final String T3_REPLY = "saga.sfo.t3.reply";

    /** T2: route active, airports certified for the model's category, rule R2, a departure slot. */
    static SagaCommand reserveSlot(SfoSaga saga, ObjectMapper json) {
        Map<String, Object> body = base(saga, "T2", "ReserveSlot");
        body.put("routeId", saga.routeId());
        body.put("flightNumber", saga.flightNumber());
        body.put("departure", utc(saga.departure()));
        body.put("arrival", utc(saga.arrival()));
        body.put("certificationCategory", saga.certificationCategory());
        body.put("minRunwayLengthMeters", saga.minRunwayLengthMeters());
        return of(T2_COMMAND, body, json);
    }

    /** Compensation of T2; also sent when a scheduled flight is cancelled. */
    static SagaCommand releaseSlot(SfoSaga saga, ObjectMapper json) {
        Map<String, Object> body = base(saga, "T2", "ReleaseSlot");
        body.put("routeId", saga.routeId());
        body.put("flightNumber", saga.flightNumber());
        return of(T2_COMPENSATE, body, json);
    }

    /** T3: the aircraft for the flight's time window (turnaround of 38 min, no maintenance due). */
    static SagaCommand reserveAircraft(SfoSaga saga, ObjectMapper json) {
        Map<String, Object> body = base(saga, "T3", "ReserveAircraft");
        body.put("aircraftRegistration", saga.aircraftRegistration());
        body.put("flightNumber", saga.flightNumber());
        body.put("departure", utc(saga.departure()));
        body.put("arrival", utc(saga.arrival()));
        return of(T3_COMMAND, body, json);
    }

    /** Gives the aircraft back when a scheduled flight is cancelled (never inside the saga: T3 is its pivot). */
    static SagaCommand releaseAircraft(SfoSaga saga, ObjectMapper json) {
        Map<String, Object> body = base(saga, "T3", "ReleaseAircraft");
        body.put("aircraftRegistration", saga.aircraftRegistration());
        body.put("flightNumber", saga.flightNumber());
        body.put("reason", "Flight cancelled");
        return of(T3_COMPENSATE, body, json);
    }

    private static Map<String, Object> base(SfoSaga saga, String step, String action) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sagaId", saga.sagaId());
        body.put("eventId", UUID.randomUUID().toString());
        body.put("step", step);
        body.put("action", action);
        // for the audit trail of the participants: the user whose request started the saga
        body.put("requestedBy", saga.startedBy());
        return body;
    }

    private static SagaCommand of(String routingKey, Map<String, Object> body, ObjectMapper json) {
        try {
            return new SagaCommand((String) body.get("eventId"), routingKey, json.writeValueAsString(body));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Saga command could not be written as JSON", e);
        }
    }

    /** ISO-8601 with the UTC offset, e.g. 2026-12-22T10:00:00Z (times are kept in UTC). */
    static String utc(LocalDateTime t) {
        return DateTimeFormatter.ISO_INSTANT.format(t.toInstant(ZoneOffset.UTC));
    }
}
