package pt.isep.sidis.flightops.saga;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The trace of the request that starts a saga is kept in the saga store and continued by its commands. */
@SpringBootTest(properties = "spring.profiles.active=stub")
@AutoConfigureObservability   // Spring Boot turns tracing off in tests unless asked
class SagaTracingTest {

    @Autowired Tracer tracer;
    @Autowired Propagator propagator;

    private final LocalDateTime departure = LocalDateTime.of(2027, 1, 15, 10, 0);

    @Test
    void aCommandSentLaterContinuesTheTraceOfTheRequest() {
        SagaTracing tracing = new SagaTracing(tracer, propagator);
        SagaStore store = new SagaStore("jdbc:h2:mem:saga-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        SfoSaga saga = SfoSaga.start("route-opo-lis", "CS-TPA", departure, departure.plusHours(1), "CAT_C", 2100, "test");
        String traceId;
        Span request = tracer.nextSpan().name("request").start();
        try (Tracer.SpanInScope ignored = tracer.withSpan(request)) {
            traceId = request.context().traceId();
            assertThat(MDC.get("traceId")).isEqualTo(traceId);   // the field of the JSON logs
            saga.tracedBy(tracing.current());
        } finally {
            request.end();
        }
        saga.send(SagaState.AWAITING_T2, SagaCommand.reserveSlot(saga, new ObjectMapper()));
        store.insert(saga, "test");

        MessageProperties message = new MessageProperties();   // no trace in this thread any more
        tracing.continueIn(store.find(saga.sagaId()).orElseThrow(), message);
        store.close();

        assertThat((String) message.getHeader("traceparent")).startsWith("00-" + traceId + "-").hasSize(55)
                .isNotEqualTo(saga.traceparent());   // a span of its own
    }

    @Test
    void withoutATraceNothingIsAdded() {
        assertThat(new SagaTracing(tracer, propagator).current()).isNull();
        assertThat(SagaTracing.off().current()).isNull();
    }
}
