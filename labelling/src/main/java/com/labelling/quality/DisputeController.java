package com.labelling.quality;

import com.labelling.auth.AuthFilter;
import com.labelling.project.Project;
import com.labelling.project.ProjectStore;
import com.labelling.task.AnnotationValidator;
import com.labelling.task.TaskService.StateConflictException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Items whose labellers never agreed enough, and the operator's final answer for each. The
 * workflow engine is told about a dispute (to route it for review); the answer is recorded here,
 * once, with who gave it.
 */
@RestController
@RequestMapping("/admin/projects/{projectId}")
public class DisputeController {

    public record Dispute(UUID itemId, String externalId, String text, JsonNode votes, double agreement, JsonNode resolution,
                          String resolvedBy, OffsetDateTime resolvedAt) {}

    public record Resolution(@NotNull JsonNode answer) {}

    private final JdbcClient jdbc;
    private final ProjectStore projects;
    private final JsonMapper json;
    private final Clock clock;

    public DisputeController(JdbcClient jdbc, ProjectStore projects, JsonMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.projects = projects;
        this.json = json;
        this.clock = clock;
    }

    /** Disputed items, unresolved first, then by externalId (at most 1000). */
    @GetMapping("/disputes")
    public List<Dispute> disputes(@PathVariable UUID projectId) {
        return find(projects.get(projectId), "true");
    }

    private List<Dispute> find(Project project, String condition, Object... params) {
        record Row(UUID id, String externalId, String text, String resolution, String resolvedBy, OffsetDateTime resolvedAt) {}
        Object[] all = new Object[params.length + 1];
        all[0] = project.id();
        System.arraycopy(params, 0, all, 1, params.length);
        return jdbc.sql("""
                        select id, external_id, text, resolution::text as resolution, resolved_by, resolved_at
                          from items where project_id = ? and status = 'DISPUTED' and %s
                         order by resolution is not null, external_id
                         limit 1000""".formatted(condition))
                .params(all).query(Row.class).list().stream()
                .map(r -> {
                    Votes v = Votes.of(project.kind(), annotations(r.id()), json);
                    return new Dispute(r.id(), r.externalId(), r.text(), v.votes(), v.agreement(),
                            r.resolution() == null ? null : json.readTree(r.resolution()), r.resolvedBy(), r.resolvedAt());
                })
                .toList();
    }

    /** The final answer for a disputed item: checked like any annotation, recorded once. */
    @PostMapping("/items/{itemId}/resolution")
    @Transactional
    public Dispute resolve(@PathVariable UUID projectId, @PathVariable UUID itemId, @Valid @RequestBody Resolution body,
            HttpServletRequest request) {
        Project project = projects.get(projectId);
        record Item(String status, String text, String resolution) {}
        Item item = jdbc.sql("select status, text, resolution::text as resolution from items where id = ? and project_id = ? for no key update")
                .params(itemId, projectId).query(Item.class).optional()
                .orElseThrow(() -> new NoSuchElementException("No item " + itemId + " in this project."));
        if (!item.status().equals("DISPUTED")) {
            throw new StateConflictException("not-disputed", "Only a disputed item can be resolved; this one is " + item.status().toLowerCase() + ".");
        }
        if (item.resolution() != null) {
            throw new StateConflictException("already-resolved", "This item was already resolved.");
        }
        JsonNode answer = AnnotationValidator.validate(project, item.text(), body.answer(), json);
        jdbc.sql("update items set resolution = cast(? as jsonb), resolved_by = ?, resolved_at = ? where id = ?")
                .params(json.writeValueAsString(answer), AuthFilter.operator(request), Timestamp.from(clock.instant()), itemId)
                .update();
        return find(project, "id = ?", itemId).getFirst();
    }

    private List<JsonNode> annotations(UUID itemId) {
        return jdbc.sql("select payload::text from annotations where item_id = ? order by created_at, id").param(itemId)
                .query(String.class).list().stream().map(p -> (JsonNode) json.readTree(p)).toList();
    }
}
