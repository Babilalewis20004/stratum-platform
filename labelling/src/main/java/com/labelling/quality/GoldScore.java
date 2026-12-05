package com.labelling.quality;

import com.labelling.project.Project;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/**
 * How well one answer matches a gold question's answer, from 0 to 1. Both are stored,
 * normalised annotations, so "exactly right" is plain equality.
 *
 * <ul>
 *   <li>Classification: 1 if the label is right, else 0.</li>
 *   <li>Spans: F1 over exact spans (same start, end and label): finding 2 of 3 entities with no
 *       wrong ones scores 0.8, not 0. Agreeing there is nothing to find scores 1.</li>
 * </ul>
 */
public final class GoldScore {

    private GoldScore() {}

    public static boolean exact(JsonNode gold, JsonNode answer) {
        return gold.equals(answer);
    }

    public static double score(Project.Kind kind, JsonNode gold, JsonNode answer) {
        if (kind == Project.Kind.CLASSIFICATION) {
            return exact(gold, answer) ? 1 : 0;
        }
        List<Span> expected = Span.of(gold);
        Set<Span> given = new HashSet<>(Span.of(answer));
        if (expected.isEmpty() && given.isEmpty()) {
            return 1;
        }
        long found = expected.stream().filter(given::contains).count();
        return 2.0 * found / (expected.size() + given.size());
    }
}
