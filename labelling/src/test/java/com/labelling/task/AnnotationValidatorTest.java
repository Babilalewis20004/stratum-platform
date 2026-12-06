package com.labelling.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.labelling.project.Project;
import com.labelling.task.AnnotationValidator.InvalidAnnotationException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class AnnotationValidatorTest {

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final Project SENTIMENT = project(Project.Kind.CLASSIFICATION, List.of("positive", "negative", "neutral"));
    static final Project ENTITIES = project(Project.Kind.SPANS, List.of("PER", "ORG", "LOC"));
    static final String TEXT = "Ada Lovelace worked in London"; // 29 characters

    static Project project(Project.Kind kind, List<String> labels) {
        return new Project(UUID.randomUUID(), "p", kind, labels, 3, 3, null, 10, null, null, null);
    }

    static JsonNode validate(Project p, String text, String annotation) {
        return AnnotationValidator.validate(p, text, JSON.readTree(annotation), JSON);
    }

    static List<String> problems(Project p, String text, String annotation) {
        try {
            validate(p, text, annotation);
        } catch (InvalidAnnotationException e) {
            return e.problems();
        }
        throw new AssertionError("expected it to be invalid: " + annotation);
    }

    @Test
    void aClassificationIsOneOfTheProjectsLabels() {
        assertThat(validate(SENTIMENT, TEXT, "{\"label\": \"positive\"}").toString()).isEqualTo("{\"label\":\"positive\"}");
        assertThat(problems(SENTIMENT, TEXT, "{\"label\": \"happy\"}")).singleElement().asString().contains("not one of");
        assertThat(problems(SENTIMENT, TEXT, "{}")).singleElement().asString().contains("required");
        assertThat(problems(SENTIMENT, TEXT, "{\"label\": 1}")).hasSize(1);
    }

    @Test
    void unknownFieldsAreErrorsNotIgnored() {
        assertThat(problems(SENTIMENT, TEXT, "{\"label\": \"positive\", \"confidence\": 0.9}"))
                .containsExactly("confidence is not a known field");
        assertThat(problems(ENTITIES, TEXT, "{\"spans\": [{\"start\": 0, \"end\": 3, \"label\": \"PER\", \"lable\": \"x\"}]}"))
                .containsExactly("spans[0].lable is not a known field");
    }

    @Test
    void spansAreStoredSortedSoEqualAnswersCompareEqual() {
        JsonNode a = validate(ENTITIES, TEXT, """
                {"spans": [{"start": 23, "end": 29, "label": "LOC"}, {"start": 0, "end": 12, "label": "PER"}]}""");
        JsonNode b = validate(ENTITIES, TEXT, """
                {"spans": [{"label": "PER", "end": 12, "start": 0}, {"start": 23, "end": 29, "label": "LOC"}]}""");
        assertThat(a).isEqualTo(b);
        assertThat(a.get("spans").get(0).get("label").asString()).isEqualTo("PER");
    }

    @Test
    void noSpansIsAValidAnswer() {
        assertThat(validate(ENTITIES, "nothing to see", "{\"spans\": []}").get("spans")).isEmpty();
        assertThat(problems(ENTITIES, TEXT, "{}")).singleElement().asString().contains("spans is required");
    }

    @Test
    void spansStayInsideTheTextAndAreNotEmpty() {
        assertThat(problems(ENTITIES, TEXT, "{\"spans\": [{\"start\": 20, \"end\": 30, \"label\": \"LOC\"}]}"))
                .singleElement().asString().contains("<= 29");
        assertThat(problems(ENTITIES, TEXT, "{\"spans\": [{\"start\": 5, \"end\": 5, \"label\": \"LOC\"}]}")).hasSize(1);
        assertThat(problems(ENTITIES, TEXT, "{\"spans\": [{\"start\": -1, \"end\": 3, \"label\": \"PER\"}]}")).hasSize(1);
        assertThat(problems(ENTITIES, TEXT, "{\"spans\": [{\"start\": 0.5, \"end\": 3, \"label\": \"PER\"}]}"))
                .singleElement().asString().contains("whole numbers");
        validate(ENTITIES, TEXT, "{\"spans\": [{\"start\": 0, \"end\": 29, \"label\": \"PER\"}]}"); // the whole text is fine
    }

    @Test
    void spansMayTouchButNotOverlap() {
        validate(ENTITIES, TEXT, "{\"spans\": [{\"start\": 0, \"end\": 3, \"label\": \"PER\"}, {\"start\": 3, \"end\": 12, \"label\": \"PER\"}]}");
        assertThat(problems(ENTITIES, TEXT, "{\"spans\": [{\"start\": 0, \"end\": 12, \"label\": \"PER\"}, {\"start\": 4, \"end\": 12, \"label\": \"ORG\"}]}"))
                .containsExactly("spans [0, 12) and [4, 12) overlap");
    }

    @Test
    void offsetsMayNotSplitACharacterInTwo() {
        String text = "Hi 😀 there"; // an emoji: two UTF-16 code units, at 3 and 4
        validate(ENTITIES, text, "{\"spans\": [{\"start\": 3, \"end\": 5, \"label\": \"ORG\"}]}");
        assertThat(problems(ENTITIES, text, "{\"spans\": [{\"start\": 4, \"end\": 5, \"label\": \"ORG\"}]}"))
                .singleElement().asString().contains("splits a character");
        assertThat(problems(ENTITIES, text, "{\"spans\": [{\"start\": 3, \"end\": 4, \"label\": \"ORG\"}]}")).hasSize(1);
    }

    @Test
    void everyProblemIsReportedAtOnce() {
        List<String> all = problems(ENTITIES, TEXT, """
                {"spans": [{"start": 0, "end": 99, "label": "PER"}, {"start": 1, "end": 2, "label": "DATE"}, 7]}""");
        assertThat(all).hasSize(3);
    }

    @Test
    void theNumberOfSpansIsBounded() {
        StringBuilder spans = new StringBuilder();
        String text = "a".repeat(AnnotationValidator.MAX_SPANS + 1);
        for (int i = 0; i <= AnnotationValidator.MAX_SPANS; i++) {
            spans.append(i == 0 ? "" : ",").append("{\"start\": ").append(i).append(", \"end\": ").append(i + 1).append(", \"label\": \"PER\"}");
        }
        assertThatThrownBy(() -> validate(ENTITIES, text + "b", "{\"spans\": [" + spans + "]}"))
                .hasMessageContaining("at most");
    }

    @Test
    void anAnnotationMustBeAnObject() {
        assertThat(problems(SENTIMENT, TEXT, "\"positive\"")).containsExactly("annotation must be a JSON object");
    }
}
