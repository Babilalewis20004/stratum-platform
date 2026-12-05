package com.labelling.task;

import com.labelling.project.Project;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Checks an annotation against its project's schema and item, and returns it normalised (spans
 * sorted), so equal judgements are stored identically and can be compared.
 *
 * <ul>
 *   <li>CLASSIFICATION: {@code {"label": "positive"}}, one of the project's labels.</li>
 *   <li>SPANS: {@code {"spans": [{"start": 0, "end": 5, "label": "PER"}]}}: offsets in UTF-16
 *       code units (as JavaScript and Java count them), end exclusive, inside the text, not
 *       splitting a surrogate pair, not overlapping. No spans is a valid answer ("nothing here").</li>
 * </ul>
 * Unknown fields are errors, so a typo can't silently drop part of an answer.
 */
public final class AnnotationValidator {

    public static final int MAX_SPANS = 200;

    private AnnotationValidator() {}

    public static JsonNode validate(Project project, String text, JsonNode annotation, JsonMapper json) {
        List<String> problems = new ArrayList<>();
        if (annotation == null || !annotation.isObject()) {
            throw new InvalidAnnotationException(List.of("annotation must be a JSON object"));
        }
        Set<String> labels = new HashSet<>(project.labels());
        ObjectNode out = json.createObjectNode();
        switch (project.kind()) {
            case CLASSIFICATION -> {
                onlyFields(annotation, Set.of("label"), "", problems);
                JsonNode label = annotation.get("label");
                if (label == null || !label.isString()) {
                    problems.add("label is required: one of " + project.labels());
                } else if (!labels.contains(label.asString())) {
                    problems.add("label '" + label.asString() + "' is not one of " + project.labels());
                } else {
                    out.put("label", label.asString());
                }
            }
            case SPANS -> {
                onlyFields(annotation, Set.of("spans"), "", problems);
                JsonNode spans = annotation.get("spans");
                if (spans == null || !spans.isArray()) {
                    problems.add("spans is required: an array, empty if nothing in the text needs a label");
                    break;
                }
                if (spans.size() > MAX_SPANS) {
                    problems.add("at most " + MAX_SPANS + " spans");
                    break;
                }
                record Span(int start, int end, String label) {}
                List<Span> valid = new ArrayList<>();
                for (int i = 0; i < spans.size(); i++) {
                    JsonNode s = spans.get(i);
                    String p = "spans[" + i + "]";
                    if (!s.isObject()) {
                        problems.add(p + " must be an object");
                        continue;
                    }
                    int before = problems.size();
                    onlyFields(s, Set.of("start", "end", "label"), p + ".", problems);
                    JsonNode start = s.get("start");
                    JsonNode end = s.get("end");
                    JsonNode label = s.get("label");
                    if (start == null || !start.isInt() || end == null || !end.isInt()) {
                        problems.add(p + ": start and end must be whole numbers");
                    } else if (start.asInt() < 0 || end.asInt() > text.length() || start.asInt() >= end.asInt()) {
                        problems.add(p + ": needs 0 <= start < end <= " + text.length() + " (the text's length)");
                    } else if (splitsSurrogate(text, start.asInt()) || splitsSurrogate(text, end.asInt())) {
                        problems.add(p + ": splits a character in two (offsets are UTF-16 code units)");
                    }
                    if (label == null || !label.isString() || !labels.contains(label.asString())) {
                        problems.add(p + ".label must be one of " + project.labels());
                    }
                    if (problems.size() == before) {
                        valid.add(new Span(start.asInt(), end.asInt(), label.asString()));
                    }
                }
                valid.sort(Comparator.comparingInt(Span::start).thenComparingInt(Span::end));
                for (int i = 1; i < valid.size(); i++) {
                    Span a = valid.get(i - 1);
                    Span b = valid.get(i);
                    if (b.start() < a.end()) {
                        problems.add("spans [" + a.start() + ", " + a.end() + ") and [" + b.start() + ", " + b.end() + ") overlap");
                    }
                }
                ArrayNode arr = out.putArray("spans");
                valid.forEach(v -> arr.addObject().put("start", v.start()).put("end", v.end()).put("label", v.label()));
            }
        }
        if (!problems.isEmpty()) {
            throw new InvalidAnnotationException(problems);
        }
        return out;
    }

    private static boolean splitsSurrogate(String text, int offset) {
        return offset > 0 && offset < text.length()
                && Character.isHighSurrogate(text.charAt(offset - 1)) && Character.isLowSurrogate(text.charAt(offset));
    }

    private static void onlyFields(JsonNode node, Set<String> allowed, String prefix, List<String> problems) {
        for (String name : node.propertyNames()) {
            if (!allowed.contains(name)) {
                problems.add(prefix + name + " is not a known field");
            }
        }
    }

    public static class InvalidAnnotationException extends RuntimeException {
        private final List<String> problems;

        public InvalidAnnotationException(List<String> problems) {
            super(String.join("; ", problems));
            this.problems = List.copyOf(problems);
        }

        public List<String> problems() {
            return problems;
        }
    }
}
