package com.labelling.quality;

import com.labelling.project.ProjectStore;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Operators only. Labellers get no view of their own accuracy here on purpose: if a labeller
 * could watch their gold count, they could tell which of their tasks were gold questions.
 */
@RestController
@RequestMapping("/admin/projects/{id}")
public class QualityController {

    private final QualityService quality;
    private final ProjectStore projects;

    public QualityController(QualityService quality, ProjectStore projects) {
        this.quality = quality;
        this.projects = projects;
    }

    /** {@code ?metric=nominal} (default) or {@code interval}, for numeric labels. */
    @GetMapping("/agreement")
    public QualityService.Agreement agreement(@PathVariable UUID id, @RequestParam(defaultValue = "nominal") String metric) {
        Krippendorff.Metric m;
        try {
            m = Krippendorff.Metric.valueOf(metric.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("metric: nominal or interval");
        }
        return quality.agreement(id, m);
    }

    /** Dawid-Skene's estimates for a classification project: priors, and each labeller's confusion matrix. */
    @GetMapping("/dawid-skene")
    public QualityService.DawidSkeneReport dawidSkene(@PathVariable UUID id) {
        return quality.dawidSkene(id);
    }

    @GetMapping("/labellers")
    public List<QualityService.LabellerQuality> labellers(@PathVariable UUID id) {
        return quality.labellers(id);
    }

    /** Complete items with their annotations and majority vote, as JSON Lines. */
    @GetMapping("/results")
    public void results(@PathVariable UUID id, HttpServletResponse response) throws IOException {
        projects.get(id); // an unknown project is a 404 problem, before any JSON Lines are started
        response.setContentType("application/x-ndjson");
        response.setCharacterEncoding("UTF-8");
        quality.writeResults(id, response.getOutputStream());
    }
}
