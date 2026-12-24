package pt.isep.sidis.flightops.saga;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.slf4j.MDC;
import org.springframework.amqp.core.MessageProperties;

import java.util.HashMap;
import java.util.Map;

/**
 * One trace for a whole saga (Assignment 3, WP2). The commands are sent by another thread, perhaps of another replica
 * and minutes later, so the trace of the request that started the saga is kept in the saga's row (W3C
 * {@code traceparent}) and every command continues it. The participants send their replies in the same trace.
 */
public class SagaTracing {

    static final String TRACEPARENT = "traceparent";
    static final String MDC_SAGA_ID = "sagaId";

    private final Tracer tracer;
    private final Propagator propagator;

    /** Both null when tracing is off: nothing is recorded or sent. */
    public SagaTracing(Tracer tracer, Propagator propagator) {
        this.tracer = tracer;
        this.propagator = propagator;
    }

    static SagaTracing off() {
        return new SagaTracing(null, null);
    }

    /** The current trace as a traceparent; null if there is none. */
    String current() {
        Span span = tracer == null || propagator == null ? null : tracer.currentSpan();
        if (span == null) {
            return null;
        }
        Map<String, String> headers = new HashMap<>();
        propagator.inject(span.context(), headers, Map::put);
        return headers.get(TRACEPARENT);
    }

    /** Records the sending of the saga's pending command as a span of its trace, which goes in the message's headers. */
    void continueIn(SfoSaga saga, MessageProperties message) {
        if (tracer == null || propagator == null || saga.traceparent() == null) {
            return;
        }
        Span span = propagator.extract(Map.of(TRACEPARENT, saga.traceparent()), Map::get)
                .kind(Span.Kind.PRODUCER)
                .name(saga.pendingRoutingKey() + " send")
                .tag("saga.id", saga.sagaId())
                .start();
        propagator.inject(span.context(), message, MessageProperties::setHeader);
        span.end();
    }

    /** {@code sagaId} in every log line until closed. */
    static MDC.MDCCloseable logged(String sagaId) {
        return MDC.putCloseable(MDC_SAGA_ID, sagaId);
    }
}
