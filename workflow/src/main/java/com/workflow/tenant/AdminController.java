package com.workflow.tenant;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.net.URI;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Operator endpoints, behind {@code X-Admin-Token} (see {@link TenantAuthFilter}). */
@RestController
@RequestMapping("/admin/tenants")
public class AdminController {

    public record CreateTenant(@NotBlank @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9 ._-]{0,99}") String name) {}

    /** The only response that ever contains the API key. */
    public record CreatedTenant(UUID id, String name, OffsetDateTime createdAt, String apiKey) {}

    private final TenantStore tenants;

    public AdminController(TenantStore tenants) {
        this.tenants = tenants;
    }

    @PostMapping
    public ResponseEntity<CreatedTenant> create(@Valid @RequestBody CreateTenant body) {
        TenantStore.Created c = tenants.create(body.name());
        return ResponseEntity.created(URI.create("/admin/tenants/" + c.tenant().id()))
                .body(new CreatedTenant(c.tenant().id(), c.tenant().name(), c.tenant().createdAt(), c.apiKey()));
    }
}
