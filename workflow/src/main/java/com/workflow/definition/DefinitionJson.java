package com.workflow.definition;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads uploaded definitions strictly (an unknown field is an error, so a typo such as
 * {@code "tiemout"} is reported rather than silently ignored) and stores them without nulls.
 */
@Component
public class DefinitionJson {

    private final JsonMapper strict;

    public DefinitionJson(JsonMapper json) {
        this.strict = json.rebuild()
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .changeDefaultPropertyInclusion(i -> i.withValueInclusion(JsonInclude.Include.NON_NULL))
                .build();
    }

    /** Parses and validates an upload; throws {@link InvalidDefinitionException} listing every problem. */
    public WorkflowDefinition parse(JsonNode body) {
        WorkflowDefinition d;
        try {
            d = strict.treeToValue(body, WorkflowDefinition.class);
        } catch (DatabindException e) {
            throw new InvalidDefinitionException(List.of(new DefinitionValidator.Violation(path(e), e.getOriginalMessage())));
        }
        if (d == null) {
            throw new InvalidDefinitionException(List.of(new DefinitionValidator.Violation("", "must be a JSON object")));
        }
        List<DefinitionValidator.Violation> violations = DefinitionValidator.validate(d);
        if (!violations.isEmpty()) {
            throw new InvalidDefinitionException(violations);
        }
        return d;
    }

    String write(WorkflowDefinition d) {
        return strict.writeValueAsString(d);
    }

    public WorkflowDefinition readStored(String stored) {
        return read(stored);
    }

    WorkflowDefinition read(String stored) {
        try {
            return strict.readValue(stored, WorkflowDefinition.class);
        } catch (JacksonException e) {
            throw new IllegalStateException("Stored definition is unreadable", e);
        }
    }

    public JsonNode toTree(WorkflowDefinition d) {
        return strict.valueToTree(d);
    }

    /** "steps[1].timeout" from Jackson's reference path. */
    private static String path(DatabindException e) {
        StringBuilder out = new StringBuilder();
        for (var ref : e.getPath()) {
            if (ref.getPropertyName() != null) {
                out.append(out.isEmpty() ? "" : ".").append(ref.getPropertyName());
            } else if (ref.getIndex() >= 0) {
                out.append('[').append(ref.getIndex()).append(']');
            }
        }
        return out.toString();
    }
}
