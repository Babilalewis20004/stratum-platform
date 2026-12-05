package com.workflow.approval;

import com.workflow.instance.InstanceCommands;
import com.workflow.tenant.TenantAuthFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The approval inbox: tasks created by approval steps, and the decisions that resume them. */
@RestController
@RequestMapping("/api/v1/approvals")
public class ApprovalController {

    public record Decision(@NotBlank @Pattern(regexp = "approve|reject") String decision,
                           @NotBlank @Size(max = 100) String decidedBy,
                           @Size(max = 500) String comment) {}

    private static final Set<String> STATUSES = Set.of("PENDING", "APPROVED", "REJECTED", "EXPIRED", "CANCELLED");

    private final ApprovalStore approvals;
    private final InstanceCommands commands;

    public ApprovalController(ApprovalStore approvals, InstanceCommands commands) {
        this.approvals = approvals;
        this.commands = commands;
    }

    @GetMapping
    public List<Approval> list(@RequestParam(required = false) String status, @RequestParam(defaultValue = "50") int limit,
            HttpServletRequest request) {
        if (status != null && !STATUSES.contains(status)) {
            throw new IllegalArgumentException("status must be one of " + STATUSES + ".");
        }
        if (limit < 1 || limit > 200) {
            throw new IllegalArgumentException("limit must be between 1 and 200.");
        }
        return approvals.list(TenantAuthFilter.tenant(request).id(), status, limit);
    }

    /** Approves or rejects; the instance resumes at once. 409 if it was already decided, expired or cancelled. */
    @PostMapping("/{id}/decision")
    public Approval decide(@PathVariable UUID id, @Valid @RequestBody Decision body, HttpServletRequest request) {
        UUID tenant = TenantAuthFilter.tenant(request).id();
        commands.decide(tenant, id, body.decision().equals("approve"), body.decidedBy(), body.comment());
        return approvals.byId(tenant, id);
    }
}
