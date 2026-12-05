package com.labelling.quality;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.labelling.project.Project;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Character-level span agreement, majority vote, gold scoring and the Wilson interval. */
class QualityMathTest {

    static final JsonMapper JSON = JsonMapper.builder().build();

    static JsonNode node(String s) {
        return JSON.readTree(s);
    }

    static JsonNode spans(String... spans) {
        return node("{\"spans\": [" + String.join(", ", spans) + "]}");
    }

    static String span(int start, int end, String label) {
        return "{\"start\": " + start + ", \"end\": " + end + ", \"label\": \"" + label + "\"}";
    }

    // --- spans as characters ------------------------------------------------------------------

    @Test
    void spanAgreementIsCharacterByCharacter() {
        // "abcdef": A says PER over abc; B says PER over ab and LOC over def; C says nothing.
        Krippendorff k = new Krippendorff(Krippendorff.Metric.NOMINAL);
        Span.addCharacters(k, 6, List.of(
                List.of(new Span(0, 3, "PER")),
                List.of(new Span(0, 2, "PER"), new Span(3, 6, "LOC")),
                List.of()));
        assertThat(k.result().alpha()).isCloseTo(-0.0737, within(0.0001)); // computed by hand, character by character
        assertThat(k.result().pairableValues()).isEqualTo(18.0);
    }

    @Test
    void segmentsGiveExactlyTheCharacterByCharacterAnswer() {
        Random random = new Random(7);
        for (int trial = 0; trial < 200; trial++) {
            int length = 1 + random.nextInt(40);
            List<List<Span>> annotations = new ArrayList<>();
            for (int a = 0; a < 1 + random.nextInt(4); a++) {
                List<Span> spans = new ArrayList<>();
                int at = 0;
                while (at < length && random.nextInt(3) > 0) {
                    int start = at + random.nextInt(length - at);
                    int end = start + 1 + random.nextInt(length - start);
                    spans.add(new Span(start, end, random.nextBoolean() ? "PER" : "LOC"));
                    at = end;
                }
                annotations.add(spans);
            }
            Krippendorff segments = new Krippendorff(Krippendorff.Metric.NOMINAL);
            Span.addCharacters(segments, length, annotations);
            Krippendorff characters = new Krippendorff(Krippendorff.Metric.NOMINAL);
            for (int c = 0; c < length; c++) {
                List<Object> values = new ArrayList<>();
                for (List<Span> spans : annotations) {
                    final int ch = c;
                    values.add(spans.stream().filter(s -> s.start() <= ch && ch < s.end()).map(Span::label).findFirst().orElse(Span.NONE));
                }
                characters.add(1, values);
            }
            assertThat(segments.result().pairableValues()).isCloseTo(characters.result().pairableValues(), within(1e-9));
            if (characters.result().alpha() == null) {
                assertThat(segments.result().alpha()).isNull();
            } else {
                assertThat(segments.result().alpha()).isCloseTo(characters.result().alpha(), within(1e-9));
            }
        }
    }

    // --- majority vote ----------------------------------------------------------------------------

    @Test
    void theMostVotedLabelWinsAndATieHasNoConsensus() {
        Votes v = Votes.of(Project.Kind.CLASSIFICATION,
                List.of(node("{\"label\": \"pos\"}"), node("{\"label\": \"neg\"}"), node("{\"label\": \"pos\"}")), JSON);
        assertThat(v.consensus()).isEqualTo(node("{\"label\": \"pos\"}"));
        assertThat(v.agreement()).isCloseTo(2 / 3.0, within(1e-9));
        assertThat(v.votes()).isEqualTo(node("{\"neg\": 1, \"pos\": 2}"));

        Votes tie = Votes.of(Project.Kind.CLASSIFICATION, List.of(node("{\"label\": \"pos\"}"), node("{\"label\": \"neg\"}")), JSON);
        assertThat(tie.consensus()).isNull();
        assertThat(tie.tie()).isTrue();
    }

    @Test
    void aSpanIsKeptWhenMoreThanHalfTheAnnotationsHaveIt() {
        Votes v = Votes.of(Project.Kind.SPANS, List.of(
                spans(span(0, 3, "PER"), span(10, 15, "LOC")),
                spans(span(0, 3, "PER"), span(10, 14, "LOC")),
                spans(span(0, 3, "PER"))), JSON);
        assertThat(v.consensus()).isEqualTo(spans(span(0, 3, "PER")));
        assertThat(v.agreement()).as("only the third annotation is exactly the consensus").isCloseTo(1 / 3.0, within(1e-9));
        assertThat(v.votes()).hasSize(3);

        Votes half = Votes.of(Project.Kind.SPANS, List.of(spans(span(0, 3, "PER")), spans()), JSON);
        assertThat(half.consensus()).as("half is not a majority").isEqualTo(spans());
    }

    // --- gold -----------------------------------------------------------------------------------------

    @Test
    void spansEarnPartialCreditOnGold() {
        JsonNode gold = spans(span(0, 3, "PER"), span(5, 9, "LOC"), span(12, 14, "ORG"));
        assertThat(GoldScore.score(Project.Kind.SPANS, gold, spans(span(0, 3, "PER"), span(5, 9, "LOC")))).isCloseTo(0.8, within(1e-9));
        assertThat(GoldScore.score(Project.Kind.SPANS, gold, spans(span(0, 3, "LOC")))).isZero();
        assertThat(GoldScore.score(Project.Kind.SPANS, spans(), spans())).isEqualTo(1.0);
        assertThat(GoldScore.score(Project.Kind.SPANS, spans(), spans(span(0, 1, "PER")))).isZero();
        assertThat(GoldScore.exact(gold, spans(span(0, 3, "PER"), span(5, 9, "LOC")))).isFalse();
        assertThat(GoldScore.score(Project.Kind.CLASSIFICATION, node("{\"label\": \"a\"}"), node("{\"label\": \"b\"}"))).isZero();
    }

    @Test
    void wilsonIntervalsMatchTheFormula() {
        Wilson w = Wilson.of(8, 10);
        assertThat(w.low()).isCloseTo(0.4902, within(0.0001));
        assertThat(w.high()).isCloseTo(0.9433, within(0.0001));
        assertThat(Wilson.of(95, 100).low()).isCloseTo(0.8882, within(0.0001));
        Wilson one = Wilson.of(1, 1);
        assertThat(one.low()).as("one lucky answer proves little").isCloseTo(0.2065, within(0.0001));
        assertThat(one.high()).isEqualTo(1.0);
        assertThat(Wilson.of(0, 5).low()).isEqualTo(0.0);
    }
}
