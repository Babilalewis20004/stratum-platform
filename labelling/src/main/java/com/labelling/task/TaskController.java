package com.labelling.task;

import com.labelling.auth.AuthFilter;
import com.labelling.project.Project;
import com.labelling.project.ProjectStore;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** What a labeller does: find work, annotate it, or skip it. */
@RestController
@RequestMapping("/api/v1")
public class TaskController {

    public record Submission(@NotNull UUID leaseToken, @NotNull JsonNode annotation) {}

    public record Release(@NotNull UUID leaseToken) {}

    private final TaskService tasks;
    private final ProjectStore projects;

    public TaskController(TaskService tasks, ProjectStore projects) {
        this.tasks = tasks;
        this.projects = projects;
    }

    @GetMapping("/projects")
    public List<Project> projects() {
        return projects.list();
    }

    /** 200 with a task (the same one again if you already hold one here), or 204 when nothing is left for you. */
    @PostMapping("/projects/{id}/tasks/next")
    public ResponseEntity<Task> next(@PathVariable UUID id, HttpServletRequest request) {
        return tasks.next(id, AuthFilter.labeller(request).id())
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    @PostMapping("/tasks/{assignmentId}/annotation")
    public ResponseEntity<Annotation> submit(@PathVariable UUID assignmentId, @Valid @RequestBody Submission body,
            HttpServletRequest request) {
        Annotation a = tasks.submit(assignmentId, AuthFilter.labeller(request).id(), body.leaseToken(), body.annotation());
        return ResponseEntity.status(HttpStatus.CREATED).body(a);
    }

    @PostMapping("/tasks/{assignmentId}/release")
    public ResponseEntity<Void> release(@PathVariable UUID assignmentId, @Valid @RequestBody Release body,
            HttpServletRequest request) {
        tasks.release(assignmentId, AuthFilter.labeller(request).id(), body.leaseToken());
        return ResponseEntity.noContent().build();
    }
}
