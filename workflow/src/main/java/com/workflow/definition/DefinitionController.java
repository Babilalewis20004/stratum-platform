package com.workflow.definition;

import com.workflow.tenant.TenantAuthFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/definitions")
public class DefinitionController {

    public record DefinitionResponse(UUID id, String name, int version, String triggerEvent, OffsetDateTime createdAt,
                                     JsonNode definition) {}

    private final DefinitionStore store;
    private final DefinitionJson json;

    public DefinitionController(DefinitionStore store, DefinitionJson json) {
        this.store = store;
        this.json = json;
    }

    /** Validates and saves the definition as the next version of its name; new events use it at once. */
    @PostMapping
    public ResponseEntity<DefinitionResponse> upload(@RequestBody JsonNode body, HttpServletRequest request) {
        WorkflowDefinition d = json.parse(body);
        StoredDefinition saved = store.save(TenantAuthFilter.tenant(request).id(), d);
        return ResponseEntity
                .created(URI.create("/api/v1/definitions/" + saved.name() + "/versions/" + saved.version()))
                .body(response(saved));
    }

    /** The newest version of each definition. */
    @GetMapping
    public List<DefinitionResponse> list(HttpServletRequest request) {
        return store.latest(TenantAuthFilter.tenant(request).id()).stream().map(this::response).toList();
    }

    /** Every version of one definition, newest first. */
    @GetMapping("/{name}")
    public List<DefinitionResponse> versions(@PathVariable String name, HttpServletRequest request) {
        return store.versions(TenantAuthFilter.tenant(request).id(), name).stream().map(this::response).toList();
    }

    @GetMapping("/{name}/versions/{version}")
    public DefinitionResponse version(@PathVariable String name, @PathVariable int version, HttpServletRequest request) {
        return response(store.get(TenantAuthFilter.tenant(request).id(), name, version));
    }

    private DefinitionResponse response(StoredDefinition s) {
        return new DefinitionResponse(s.id(), s.name(), s.version(), s.definition().trigger().event(), s.createdAt(),
                json.toTree(s.definition()));
    }
}
