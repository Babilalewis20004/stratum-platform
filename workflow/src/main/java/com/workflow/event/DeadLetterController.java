package com.workflow.event;

import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Operator endpoints for the dead-letter topic (see {@link com.workflow.tenant.TenantAuthFilter}). */
@RestController
@RequestMapping("/admin/dead-letters")
public class DeadLetterController {

    private final DeadLetters deadLetters;

    public DeadLetterController(DeadLetters deadLetters) {
        this.deadLetters = deadLetters;
    }

    /** Parked records, newest first, with why they were parked and how often they were replayed. */
    @GetMapping
    public List<DeadLetters.DeadLetter> list(@RequestParam(defaultValue = "50") int limit) {
        if (limit < 1 || limit > 500) {
            throw new IllegalArgumentException("limit must be between 1 and 500.");
        }
        return deadLetters.list(limit);
    }

    @PostMapping("/{partition}/{offset}/replay")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public DeadLetters.Replayed replay(@PathVariable int partition, @PathVariable long offset,
            @RequestParam(defaultValue = "false") boolean force, jakarta.servlet.http.HttpServletRequest request) {
        return deadLetters.replay(partition, offset, force, com.workflow.tenant.TenantAuthFilter.operator(request));
    }

    /** Replays every parked record that was never replayed. */
    @PostMapping("/replay")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, List<DeadLetters.Replayed>> replayAll(jakarta.servlet.http.HttpServletRequest request) {
        return Map.of("replayed", deadLetters.replayAll(com.workflow.tenant.TenantAuthFilter.operator(request)));
    }
}
