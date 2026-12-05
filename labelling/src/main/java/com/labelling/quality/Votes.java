package com.labelling.quality;

import com.labelling.project.Project;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Majority vote: the answer an item's annotations settle on, counting every labeller equally.
 *
 * <ul>
 *   <li>Classification: the label with the most votes. A tie for most has no consensus: picking
 *       one would be a coin toss presented as a fact.</li>
 *   <li>Spans: every span (same start, end and label) that more than half of the annotations
 *       contain. That is always a valid annotation: two spans each chosen by a majority were
 *       both chosen by some labeller, whose spans can't overlap, so they don't either.</li>
 * </ul>
 *
 * @param consensus the answer, as a stored annotation would look, or null on a tie
 * @param agreement the share of annotations that are exactly the consensus (for a tie, the share of the most popular label)
 * @param votes     classification: {@code {"label": count}}; spans: each distinct span with its count
 */
public record Votes(JsonNode consensus, double agreement, boolean tie, JsonNode votes) {

    public static Votes of(Project.Kind kind, List<JsonNode> annotations, JsonMapper json) {
        if (annotations.isEmpty()) {
            throw new IllegalArgumentException("no annotations");
        }
        return kind == Project.Kind.CLASSIFICATION ? classification(annotations, json) : spans(annotations, json);
    }

    private static Votes classification(List<JsonNode> annotations, JsonMapper json) {
        Map<String, Integer> counts = new TreeMap<>();
        annotations.forEach(a -> counts.merge(a.get("label").asString(), 1, Integer::sum));
        int top = counts.values().stream().max(Integer::compare).orElseThrow();
        List<String> leaders = counts.entrySet().stream().filter(e -> e.getValue() == top).map(Map.Entry::getKey).toList();
        ObjectNode votes = json.createObjectNode();
        counts.forEach(votes::put);
        double share = (double) top / annotations.size();
        if (leaders.size() > 1) {
            return new Votes(null, share, true, votes);
        }
        return new Votes(json.createObjectNode().put("label", leaders.getFirst()), share, false, votes);
    }

    private static Votes spans(List<JsonNode> annotations, JsonMapper json) {
        Map<Span, Integer> counts = new TreeMap<>(Span.ORDER);
        annotations.forEach(a -> Span.of(a).forEach(s -> counts.merge(s, 1, Integer::sum)));
        ArrayNode votes = json.createArrayNode();
        ArrayNode chosen = json.createArrayNode();
        counts.forEach((s, n) -> {
            votes.addObject().put("start", s.start()).put("end", s.end()).put("label", s.label()).put("votes", n);
            if (2 * n > annotations.size()) {
                chosen.add(spanNode(s, json));
            }
        });
        ObjectNode consensus = json.createObjectNode();
        consensus.set("spans", chosen);
        long same = annotations.stream().filter(consensus::equals).count();
        return new Votes(consensus, (double) same / annotations.size(), false, votes);
    }

    static ObjectNode spanNode(Span s, JsonMapper json) {
        return json.createObjectNode().put("start", s.start()).put("end", s.end()).put("label", s.label());
    }
}
