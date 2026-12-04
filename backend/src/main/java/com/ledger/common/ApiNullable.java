package com.ledger.common;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a response field that can be JSON {@code null}. Every other response field is
 * published in the OpenAPI spec as required and non-null, so the generated TypeScript client
 * types are exact: {@code description: string | null}, but {@code id: string}.
 *
 * <p>A declaration annotation (not a TYPE_USE one like JSpecify's) so that springdoc can see
 * it on the field generated from a record component.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.RECORD_COMPONENT, ElementType.PARAMETER})
public @interface ApiNullable {
}
