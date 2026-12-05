package com.workflow.definition;

import tools.jackson.databind.JsonNode;

/**
 * A test on the triggering event's payload: {@code path} is a JSON Pointer (RFC 6901), such as
 * {@code /entries/0/amountMinorUnits}. Deliberately not an expression language: tenants upload
 * these, so they can compare values but never run code.
 *
 * <p>Numbers compare by value ({@code 100000} equals {@code 100000.0}); strings and booleans
 * support only equality and {@code in}. A missing field, or one of the wrong type, fails every
 * test except {@code exists: false}.
 */
public record Condition(String path, String op, JsonNode value) {

    public enum Op {
        EQ("eq"), NE("ne"), GT("gt"), GTE("gte"), LT("lt"), LTE("lte"), IN("in"), EXISTS("exists");

        public final String code;

        Op(String code) {
            this.code = code;
        }

        public static Op of(String code) {
            for (Op op : values()) {
                if (op.code.equals(code)) {
                    return op;
                }
            }
            return null;
        }

        boolean ordering() {
            return this == GT || this == GTE || this == LT || this == LTE;
        }
    }

    /** Assumes the condition passed {@link DefinitionValidator}. */
    public boolean test(JsonNode payload) {
        Op operator = Op.of(op);
        JsonNode actual = payload.at(path);
        boolean present = !actual.isMissingNode() && !actual.isNull();
        if (operator == Op.EXISTS) {
            return present == value.asBoolean();
        }
        if (!present) {
            return false;
        }
        return switch (operator) {
            case EQ -> same(actual, value);
            case NE -> !same(actual, value);
            case IN -> {
                for (JsonNode candidate : value) {
                    if (same(actual, candidate)) {
                        yield true;
                    }
                }
                yield false;
            }
            default -> {
                if (!actual.isNumber()) {
                    yield false;
                }
                int c = actual.decimalValue().compareTo(value.decimalValue());
                yield switch (operator) {
                    case GT -> c > 0;
                    case GTE -> c >= 0;
                    case LT -> c < 0;
                    case LTE -> c <= 0;
                    default -> throw new IllegalStateException(op);
                };
            }
        };
    }

    private static boolean same(JsonNode a, JsonNode b) {
        if (a.isNumber() && b.isNumber()) {
            return a.decimalValue().compareTo(b.decimalValue()) == 0;
        }
        return a.equals(b);
    }

    /** For the validator: a problem with this condition, or null. */
    String problem() {
        if (path == null || !(path.isEmpty() || path.startsWith("/"))) {
            return "path must be a JSON Pointer such as /entries/0/amountMinorUnits";
        }
        Op operator = Op.of(op);
        if (operator == null) {
            return "op must be one of eq, ne, gt, gte, lt, lte, in, exists";
        }
        if (value == null || value.isNull() || value.isMissingNode()) {
            return "value is required";
        }
        if (operator.ordering() && !value.isNumber()) {
            return op + " compares numbers: value must be a number";
        }
        if (operator == Op.IN && (!value.isArray() || value.isEmpty())) {
            return "in needs a non-empty array of values";
        }
        if (operator == Op.EXISTS && !value.isBoolean()) {
            return "exists takes true or false";
        }
        if ((operator == Op.EQ || operator == Op.NE) && (value.isObject() || value.isArray())) {
            return op + " compares a single value, not an object or array";
        }
        return null;
    }

}
