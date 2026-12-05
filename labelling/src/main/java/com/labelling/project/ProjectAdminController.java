package com.labelling.project;

import com.labelling.LabellingProperties;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Operators create projects and import their items. */
@RestController
@RequestMapping("/admin/projects")
public class ProjectAdminController {

    private final ProjectStore projects;
    private final LabellingProperties props;

    public ProjectAdminController(ProjectStore projects, LabellingProperties props) {
        this.projects = projects;
        this.props = props;
    }

    @PostMapping
    public ResponseEntity<Project> create(@RequestBody ProjectStore.NewProject body) {
        Project p = projects.create(body);
        return ResponseEntity.created(URI.create("/admin/projects/" + p.id())).body(p);
    }

    @GetMapping
    public List<Project> list() {
        return projects.list();
    }

    @GetMapping("/{id}")
    public Project get(@PathVariable UUID id) {
        return projects.get(id);
    }

    @GetMapping("/{id}/stats")
    public ProjectStore.Stats stats(@PathVariable UUID id) {
        return projects.stats(id);
    }

    /** JSON Lines body (application/x-ndjson or text/plain): one {@code {"externalId", "text"}} per line. */
    @PostMapping(path = "/{id}/items", consumes = {"application/x-ndjson", "application/jsonl", "text/plain"})
    public ProjectStore.ImportResult importItems(@PathVariable UUID id, @RequestBody String body) {
        return projects.importItems(id, body, props.maxImport());
    }
}
