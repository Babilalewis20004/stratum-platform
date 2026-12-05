package com.workflow.definition;

import java.util.List;

public class InvalidDefinitionException extends RuntimeException {

    private final transient List<DefinitionValidator.Violation> violations;

    public InvalidDefinitionException(List<DefinitionValidator.Violation> violations) {
        super(violations.toString());
        this.violations = List.copyOf(violations);
    }

    public List<DefinitionValidator.Violation> violations() {
        return violations;
    }
}
