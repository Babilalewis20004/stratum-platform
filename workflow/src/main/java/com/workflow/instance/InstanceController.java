package com.workflow.instance;

import com.workflow.tenant.TenantAuthFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/instances")
public class InstanceController {

    public record CancelRequest(@jakarta.validation.constraints.Size(max = 500) String reason) {}

    private final InstanceStore store;
    private final InstanceCommands commands;

    public InstanceController(InstanceStore store, InstanceCommands commands) {
        this.store = store;
        this.commands = commands;
    }

    @GetMapping
    public InstanceStore.Page list(@RequestParam(required = false) String status,
            @RequestParam(required = false) UUID aggregateId,
            @RequestParam(defaultValue = "20") int limit,
            @RequestParam(required = false) String cursor,
            HttpServletRequest request) {
        if (status != null && !InstanceStore.STATUSES.contains(status)) {
            throw new IllegalArgumentException("status must be one of " + InstanceStore.STATUSES + ".");
        }
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit must be between 1 and 100.");
        }
        return store.list(TenantAuthFilter.tenant(request).id(), status, aggregateId, limit, cursor);
    }

    @GetMapping("/{id}")
    public InstanceView get(@PathVariable UUID id, HttpServletRequest request) {
        return store.get(TenantAuthFilter.tenant(request).id(), id);
    }

    /** The instance's timeline, oldest first. */
    @GetMapping("/{id}/history")
    public java.util.List<InstanceView.HistoryEntry> history(@PathVariable UUID id, HttpServletRequest request) {
        return store.history(TenantAuthFilter.tenant(request).id(), id);
    }

    /**
     * Stops an instance that hasn't finished; its open approvals are cancelled and its completed
     * transfers undone. 200 if it stopped (or started undoing) at once; 202 if a step is running,
     * in which case it stops when that step finishes.
     */
    @org.springframework.web.bind.annotation.PostMapping("/{id}/cancel")
    public org.springframework.http.ResponseEntity<InstanceView> cancel(@PathVariable UUID id,
            @jakarta.validation.Valid @org.springframework.web.bind.annotation.RequestBody(required = false) CancelRequest body,
            HttpServletRequest request) {
        UUID tenant = TenantAuthFilter.tenant(request).id();
        boolean now = commands.cancel(tenant, id, body == null || body.reason() == null ? "cancelled" : "cancelled: " + body.reason());
        return org.springframework.http.ResponseEntity.status(now ? 200 : 202).body(store.get(tenant, id));
    }
}
