package com.workflow.web;

import com.workflow.definition.DefinitionStore;
import com.workflow.definition.InvalidDefinitionException;
import com.workflow.tenant.TenantStore;
import java.util.NoSuchElementException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/** Domain errors as problem JSON. Spring's own (400 for bad JSON or validation) come from the base class. */
@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    @ExceptionHandler
    ProblemDetail invalidDefinition(InvalidDefinitionException e) {
        ProblemDetail p = Problems.of(HttpStatus.BAD_REQUEST, "invalid-definition", "Invalid workflow definition",
                e.violations().size() + " problem" + (e.violations().size() == 1 ? "" : "s") + " in the definition.");
        p.setProperty("errors", e.violations());
        return p;
    }

    @ExceptionHandler
    ProblemDetail nameTaken(TenantStore.NameTakenException e) {
        return Problems.of(HttpStatus.CONFLICT, "tenant-exists", "Tenant exists", e.getMessage());
    }

    @ExceptionHandler
    ProblemDetail concurrentVersion(DefinitionStore.ConcurrentVersionException e) {
        return Problems.of(HttpStatus.CONFLICT, "concurrent-update", "Concurrent update", e.getMessage());
    }

    @ExceptionHandler
    ProblemDetail stateConflict(com.workflow.instance.InstanceCommands.StateConflictException e) {
        return Problems.of(HttpStatus.CONFLICT, "state-conflict", "Not allowed in this state", e.getMessage());
    }

    @ExceptionHandler
    ProblemDetail badArgument(IllegalArgumentException e) {
        return Problems.of(HttpStatus.BAD_REQUEST, "invalid-request", "Invalid request", e.getMessage());
    }

    @ExceptionHandler
    ProblemDetail notFound(NoSuchElementException e) {
        return Problems.of(HttpStatus.NOT_FOUND, "not-found", "Not found", e.getMessage());
    }
}
