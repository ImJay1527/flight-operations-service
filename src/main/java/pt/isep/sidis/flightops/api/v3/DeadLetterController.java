package pt.isep.sidis.flightops.api.v3;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import pt.isep.sidis.flightops.common.exceptions.ServiceUnavailableException;
import pt.isep.sidis.flightops.messaging.DeadLetters;

import java.util.List;

/** The dead-letter queues of this service, for an administrator (WP3; procedure in docs/operations.md). */
@RestController
@RequestMapping("/api/v3/admin/dead-letters")
@PreAuthorize("hasRole('ADMIN')")
@Tag(name = "Dead letters", description = "Messages that could not be processed: inspect and reprocess")
public class DeadLetterController {

    private final ObjectProvider<DeadLetters> deadLetters;

    public DeadLetterController(ObjectProvider<DeadLetters> deadLetters) {
        this.deadLetters = deadLetters;
    }

    @Operation(summary = "The messages in a dead-letter queue (they stay there)")
    @GetMapping("/{queue}")
    public List<DeadLetters.DeadLetter> inspect(@PathVariable String queue,
                                                @RequestParam(defaultValue = "20") @Min(1) @Max(500) int limit) {
        return deadLetters().inspect(queue, limit);
    }

    @Operation(summary = "Send them back to the queues they came from, once the cause is fixed")
    @PostMapping("/{queue}/reprocess")
    public DeadLetters.Result reprocess(@PathVariable String queue,
                                        @RequestParam(defaultValue = "100") @Min(1) @Max(500) int limit) {
        return deadLetters().reprocess(queue, limit);
    }

    private DeadLetters deadLetters() {
        DeadLetters bean = deadLetters.getIfAvailable();
        if (bean == null) {
            throw new ServiceUnavailableException("Messaging is off here");
        }
        return bean;
    }
}
