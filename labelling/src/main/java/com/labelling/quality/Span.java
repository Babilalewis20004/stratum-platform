package com.labelling.quality;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeSet;
import tools.jackson.databind.JsonNode;

/** A labelled stretch of text, [start, end) in UTF-16 code units, as stored by the validator. */
public record Span(int start, int end, String label) {

    public static final Comparator<Span> ORDER =
            Comparator.comparingInt(Span::start).thenComparingInt(Span::end).thenComparing(Span::label);

    /** The spans of a stored (already validated, so sorted and non-overlapping) span annotation. */
    public static List<Span> of(JsonNode payload) {
        List<Span> spans = new ArrayList<>();
        for (JsonNode s : payload.get("spans")) {
            spans.add(new Span(s.get("start").asInt(), s.get("end").asInt(), s.get("label").asString()));
        }
        return spans;
    }

    /** The label "no label here", for agreement: distinct from every real label, which can't be empty. */
    public static final String NONE = "";

    /**
     * Feeds one item's span annotations to alpha, character by character: each character is a
     * unit, valued with the label of the span covering it in each annotation, or {@link #NONE}.
     * Characters between consecutive span boundaries have identical values, so each such stretch
     * is added once, weighted by its length: the result equals the character-by-character one.
     */
    public static void addCharacters(Krippendorff alpha, int textLength, List<List<Span>> annotations) {
        TreeSet<Integer> bounds = new TreeSet<>(List.of(0, textLength));
        for (List<Span> spans : annotations) {
            for (Span s : spans) {
                bounds.add(s.start());
                bounds.add(s.end());
            }
        }
        int[] next = new int[annotations.size()]; // per annotation: first span not yet passed
        Integer from = bounds.first();
        for (Integer to : bounds.tailSet(from, false)) {
            List<String> values = new ArrayList<>(annotations.size());
            for (int a = 0; a < annotations.size(); a++) {
                List<Span> spans = annotations.get(a);
                while (next[a] < spans.size() && spans.get(next[a]).end() <= from) {
                    next[a]++;
                }
                Span s = next[a] < spans.size() ? spans.get(next[a]) : null;
                values.add(s != null && s.start() <= from ? s.label() : NONE);
            }
            alpha.add(to - from, values);
            from = to;
        }
    }
}
