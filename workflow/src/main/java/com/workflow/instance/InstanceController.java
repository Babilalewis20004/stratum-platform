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

    private final InstanceStore store;

    public InstanceController(InstanceStore store) {
        this.store = store;
    }

    @GetMapping
    public InstanceStore.Page list(@RequestParam(required = false) String status,
            @RequestParam(defaultValue = "20") int limit,
            @RequestParam(required = false) String cursor,
            HttpServletRequest request) {
        if (status != null && !InstanceStore.STATUSES.contains(status)) {
            throw new IllegalArgumentException("status must be one of " + InstanceStore.STATUSES + ".");
        }
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit must be between 1 and 100.");
        }
        return store.list(TenantAuthFilter.tenant(request).id(), status, limit, cursor);
    }

    @GetMapping("/{id}")
    public InstanceView get(@PathVariable UUID id, HttpServletRequest request) {
        return store.get(TenantAuthFilter.tenant(request).id(), id);
    }
}
