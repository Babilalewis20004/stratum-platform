package com.workflow.definition;

import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * A workflow as a tenant uploads it. Every field is optional at this level (wrapper types,
 * nullable lists): {@link DefinitionValidator} decides what is required for each step type and
 * reports every problem at once, with its path.
 *
 * <pre>
 * {
 *   "name": "large-transfer-review",
 *   "description": "A person approves any transfer of 1,000.00 or more; a rejection reverses it.",
 *   "trigger": {
 *     "event": "journal.transaction.posted",
 *     "when": [ { "path": "/entries/0/amountMinorUnits", "op": "gte", "value": 100000 } ]
 *   },
 *   "steps": [
 *     { "id": "review", "type": "approval", "timeout": "P1D",
 *       "on": { "approved": "done", "rejected": "reverse", "timeout": "reverse" } },
 *     { "id": "reverse", "type": "ledger.reverse", "next": "reversed" },
 *     { "id": "done", "type": "end" },
 *     { "id": "reversed", "type": "end" }
 *   ]
 * }
 * </pre>
 */
public record WorkflowDefinition(String name, String description, Trigger trigger, List<Step> steps) {

    /** Starts the workflow for each event of this type whose payload meets every condition. */
    public record Trigger(String event, List<Condition> when) {}

    /**
     * One step. Which fields apply depends on {@code type}:
     * <ul>
     *   <li>{@code approval}: waits for a person; {@code on.approved}, {@code on.rejected}, and
     *       with a {@code timeout}, {@code on.timeout}. Optional {@code assignee} (a role name).</li>
     *   <li>{@code wait}: pauses for {@code duration}, then {@code next}.</li>
     *   <li>{@code branch}: the first of {@code cases} whose conditions all hold, else {@code otherwise}.</li>
     *   <li>{@code ledger.reverse}: reverses the ledger transaction that triggered the workflow, then {@code next}.</li>
     *   <li>{@code ledger.transfer}: posts a transfer of {@code amount} from the {@code debit} to the
     *       {@code credit} account (in {@code currency}, by default the event's), then {@code next}.
     *       If the workflow later fails or is cancelled, the transfer is reversed (compensation).</li>
     *   <li>{@code fail}: stops the workflow as FAILED with {@code reason}, undoing its transfers.</li>
     *   <li>{@code end}: finishes the workflow.</li>
     * </ul>
     */
    public record Step(
            String id,
            String type,
            String next,
            Map<String, String> on,
            String timeout,
            String duration,
            String assignee,
            List<Case> cases,
            String otherwise,
            Ref debit,
            Ref credit,
            Ref amount,
            Ref currency,
            String reason) {}

    public record Case(List<Condition> when, String next) {}

    /**
     * A value a step needs: either fixed in the definition ({@code {"value": 5000}}) or read from
     * the triggering event ({@code {"path": "/entries/0/amountMinorUnits"}}, a JSON Pointer).
     */
    public record Ref(JsonNode value, String path) {

        /** The value for this event; missing if the event lacks the field. */
        public JsonNode resolve(JsonNode payload) {
            return path != null ? payload.at(path) : value;
        }

        @Override
        public String toString() {
            return path != null ? path : String.valueOf(value);
        }
    }
}
