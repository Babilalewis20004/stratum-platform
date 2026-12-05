package com.labelling.web;

import com.labelling.labeller.LabellerStore;
import com.labelling.project.ProjectStore;
import com.labelling.task.AnnotationValidator;
import com.labelling.task.TaskService;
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
    ProblemDetail invalidAnnotation(AnnotationValidator.InvalidAnnotationException e) {
        ProblemDetail p = Problems.of(HttpStatus.BAD_REQUEST, "invalid-annotation", "Invalid annotation", e.getMessage());
        p.setProperty("errors", e.problems());
        return p;
    }

    @ExceptionHandler
    ProblemDetail invalidImport(ProjectStore.InvalidImportException e) {
        ProblemDetail p = Problems.of(HttpStatus.BAD_REQUEST, "invalid-import", "Invalid import", e.getMessage());
        p.setProperty("errors", e.errors());
        return p;
    }

    @ExceptionHandler
    ProblemDetail state(TaskService.StateConflictException e) {
        return Problems.of(HttpStatus.CONFLICT, e.code(), "Not allowed in this state", e.getMessage());
    }

    @ExceptionHandler
    ProblemDetail labellerExists(LabellerStore.NameTakenException e) {
        return Problems.of(HttpStatus.CONFLICT, "labeller-exists", "Labeller exists", e.getMessage());
    }

    @ExceptionHandler
    ProblemDetail projectExists(ProjectStore.NameTakenException e) {
        return Problems.of(HttpStatus.CONFLICT, "project-exists", "Project exists", e.getMessage());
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
