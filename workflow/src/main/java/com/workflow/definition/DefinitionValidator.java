package com.workflow.definition;

import com.workflow.definition.WorkflowDefinition.Case;
import com.workflow.definition.WorkflowDefinition.Step;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Checks an uploaded definition and reports every problem at once, each with a JSON path
 * ({@code steps[2].on.rejected}), so a tenant can fix them all in one go.
 *
 * <p>Beyond field checks it validates the graph: every reference resolves, every step is
 * reachable from the first one, and there are no cycles, so every run finishes at an
 * {@code end} step. (Waiting again is expressed with a {@code wait} step, not a loop.)
 */
public final class DefinitionValidator {

    public record Violation(String path, String message) {}

    public static final int MAX_STEPS = 50;
    public static final Duration MAX_DURATION = Duration.ofDays(90);
    private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9-]{0,62}");
    private static final Pattern STEP_ID = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{0,62}");
    private static final Pattern EVENT = Pattern.compile("[a-z][a-z0-9_.]{0,99}");
    /** The ledger event a ledger.reverse step can act on: it reverses the triggering transaction. */
    public static final String TRANSACTION_POSTED = "journal.transaction.posted";

    /** Which fields each step type takes, beyond id and type. */
    private static final Map<String, Set<String>> FIELDS = Map.of(
            "approval", Set.of("on", "timeout", "assignee"),
            "wait", Set.of("duration", "next"),
            "branch", Set.of("cases", "otherwise"),
            "ledger.reverse", Set.of("next"),
            "ledger.transfer", Set.of("next", "debit", "credit", "amount", "currency"),
            "fail", Set.of("reason"),
            "end", Set.of());
    private static final String TYPES = "approval, wait, branch, ledger.reverse, ledger.transfer, fail, end";
    private static final Pattern UUID_TEXT = Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");

    private DefinitionValidator() {}

    public static List<Violation> validate(WorkflowDefinition d) {
        List<Violation> out = new ArrayList<>();
        if (d.name() == null || !NAME.matcher(d.name()).matches()) {
            out.add(new Violation("name", "must be 1-63 lowercase letters, digits or hyphens, starting with a letter or digit"));
        }
        if (d.description() != null && d.description().length() > 500) {
            out.add(new Violation("description", "must be at most 500 characters"));
        }
        validateTrigger(d, out);

        List<Step> steps = d.steps() == null ? List.of() : d.steps();
        if (steps.isEmpty()) {
            out.add(new Violation("steps", "at least one step is required"));
            return out;
        }
        if (steps.size() > MAX_STEPS) {
            out.add(new Violation("steps", "at most " + MAX_STEPS + " steps"));
            return out;
        }

        Map<String, Integer> index = new LinkedHashMap<>();
        for (int i = 0; i < steps.size(); i++) {
            Step s = steps.get(i);
            String p = "steps[" + i + "]";
            if (s == null) {
                out.add(new Violation(p, "must be an object"));
                continue;
            }
            if (s.id() == null || !STEP_ID.matcher(s.id()).matches()) {
                out.add(new Violation(p + ".id", "must be 1-63 letters, digits, '_' or '-', starting with a letter"));
            } else if (index.putIfAbsent(s.id(), i) != null) {
                out.add(new Violation(p + ".id", "duplicate step id '" + s.id() + "'"));
            }
        }

        Map<String, List<String>> edges = new HashMap<>();
        for (int i = 0; i < steps.size(); i++) {
            Step s = steps.get(i);
            if (s != null) {
                validateStep(d, s, "steps[" + i + "]", index, edges, out);
            }
        }

        // Graph checks only make sense once every reference resolves.
        if (out.stream().noneMatch(v -> v.path().startsWith("steps"))) {
            validateGraph(steps, edges, out);
        }
        return out;
    }

    private static void validateTrigger(WorkflowDefinition d, List<Violation> out) {
        if (d.trigger() == null) {
            out.add(new Violation("trigger", "is required"));
            return;
        }
        if (d.trigger().event() == null || !EVENT.matcher(d.trigger().event()).matches()) {
            out.add(new Violation("trigger.event", "must be an event type such as journal.transaction.posted or labelling.item.disputed"));
        }
        validateConditions(d.trigger().when(), "trigger.when", out);
    }

    private static void validateConditions(List<Condition> conditions, String path, List<Violation> out) {
        if (conditions == null) {
            return;
        }
        if (conditions.size() > 20) {
            out.add(new Violation(path, "at most 20 conditions"));
        }
        for (int i = 0; i < conditions.size(); i++) {
            Condition c = conditions.get(i);
            String problem = c == null ? "must be an object" : c.problem();
            if (problem != null) {
                out.add(new Violation(path + "[" + i + "]", problem));
            }
        }
    }

    private static void validateStep(WorkflowDefinition d, Step s, String p, Map<String, Integer> index,
            Map<String, List<String>> edges, List<Violation> out) {
        Set<String> allowed = s.type() == null ? null : FIELDS.get(s.type());
        if (allowed == null) {
            out.add(new Violation(p + ".type", "must be one of " + TYPES));
            return;
        }
        Map<String, Object> present = new LinkedHashMap<>();
        present.put("next", s.next());
        present.put("on", s.on());
        present.put("timeout", s.timeout());
        present.put("duration", s.duration());
        present.put("assignee", s.assignee());
        present.put("cases", s.cases());
        present.put("otherwise", s.otherwise());
        present.put("debit", s.debit());
        present.put("credit", s.credit());
        present.put("amount", s.amount());
        present.put("currency", s.currency());
        present.put("reason", s.reason());
        present.forEach((field, value) -> {
            if (value != null && !allowed.contains(field)) {
                out.add(new Violation(p + "." + field, "not allowed on a " + s.type() + " step"));
            }
        });

        List<String> targets = new ArrayList<>();
        edges.put(s.id(), targets);
        switch (s.type()) {
            case "approval" -> {
                Map<String, String> on = s.on() == null ? Map.of() : s.on();
                Set<String> outcomes = new HashSet<>(Set.of("approved", "rejected"));
                if (s.timeout() != null) {
                    outcomes.add("timeout");
                    duration(s.timeout(), p + ".timeout", out);
                }
                for (String outcome : outcomes) {
                    reference(on.get(outcome), p + ".on." + outcome, index, targets, out);
                }
                for (String key : on.keySet()) {
                    if (!outcomes.contains(key)) {
                        out.add(new Violation(p + ".on." + key, key.equals("timeout")
                                ? "only allowed with a timeout" : "approval outcomes are approved, rejected and timeout"));
                    }
                }
                if (s.assignee() != null && !s.assignee().matches("[A-Za-z][A-Za-z0-9_-]{0,62}")) {
                    out.add(new Violation(p + ".assignee", "must be a role name"));
                }
            }
            case "wait" -> {
                if (s.duration() == null) {
                    out.add(new Violation(p + ".duration", "is required"));
                } else {
                    duration(s.duration(), p + ".duration", out);
                }
                reference(s.next(), p + ".next", index, targets, out);
            }
            case "branch" -> {
                List<Case> cases = s.cases() == null ? List.of() : s.cases();
                if (cases.isEmpty()) {
                    out.add(new Violation(p + ".cases", "at least one case is required"));
                }
                for (int i = 0; i < cases.size(); i++) {
                    Case c = cases.get(i);
                    String cp = p + ".cases[" + i + "]";
                    if (c == null || c.when() == null || c.when().isEmpty()) {
                        out.add(new Violation(cp + ".when", "at least one condition is required"));
                    } else {
                        validateConditions(c.when(), cp + ".when", out);
                    }
                    reference(c == null ? null : c.next(), cp + ".next", index, targets, out);
                }
                reference(s.otherwise(), p + ".otherwise", index, targets, out);
            }
            case "ledger.reverse" -> {
                if (d.trigger() != null && !TRANSACTION_POSTED.equals(d.trigger().event())) {
                    out.add(new Violation(p + ".type", "ledger.reverse reverses the triggering transaction, so the trigger must be "
                            + TRANSACTION_POSTED));
                }
                reference(s.next(), p + ".next", index, targets, out);
            }
            case "ledger.transfer" -> {
                ref(s.debit(), p + ".debit", true, "an account id",
                        v -> v.isString() && UUID_TEXT.matcher(v.asString()).matches(), out);
                ref(s.credit(), p + ".credit", true, "an account id",
                        v -> v.isString() && UUID_TEXT.matcher(v.asString()).matches(), out);
                ref(s.amount(), p + ".amount", true, "a positive whole number of minor units",
                        v -> v.isIntegralNumber() && v.canConvertToLong() && v.asLong() > 0, out);
                ref(s.currency(), p + ".currency", false, "a currency code such as GBP",
                        v -> v.isString() && CURRENCY.matcher(v.asString()).matches(), out);
                if (s.debit() != null && s.credit() != null && s.debit().path() == null
                        && s.debit().equals(s.credit())) {
                    out.add(new Violation(p + ".credit", "must differ from debit"));
                }
                reference(s.next(), p + ".next", index, targets, out);
            }
            case "fail" -> {
                if (s.reason() == null || s.reason().isBlank() || s.reason().length() > 500) {
                    out.add(new Violation(p + ".reason", "is required, at most 500 characters"));
                }
            }
            default -> {
                // end: no outgoing edges
            }
        }
    }

    /** A {@code {"value": ...}} that passes {@code valid}, or a {@code {"path": "/..."}} read at run time. */
    private static void ref(WorkflowDefinition.Ref r, String path, boolean required, String expected,
            java.util.function.Predicate<tools.jackson.databind.JsonNode> valid, List<Violation> out) {
        if (r == null) {
            if (required) {
                out.add(new Violation(path, "is required: {\"value\": ...} or {\"path\": \"/...\"}"));
            }
            return;
        }
        boolean hasValue = r.value() != null && !r.value().isNull();
        if (hasValue == (r.path() != null)) {
            out.add(new Violation(path, "needs exactly one of value or path"));
        } else if (r.path() != null && !r.path().startsWith("/")) {
            out.add(new Violation(path + ".path", "must be a JSON Pointer such as /entries/0/amountMinorUnits"));
        } else if (hasValue && !valid.test(r.value())) {
            out.add(new Violation(path + ".value", "must be " + expected));
        }
    }

    private static void reference(String target, String path, Map<String, Integer> index, List<String> targets,
            List<Violation> out) {
        if (target == null) {
            out.add(new Violation(path, "is required"));
        } else if (!index.containsKey(target)) {
            out.add(new Violation(path, "no step with id '" + target + "'"));
        } else {
            targets.add(target);
        }
    }

    private static void duration(String value, String path, List<Violation> out) {
        try {
            Duration d = Duration.parse(value);
            if (d.isNegative() || d.isZero() || d.compareTo(MAX_DURATION) > 0) {
                out.add(new Violation(path, "must be positive and at most 90 days"));
            }
        } catch (DateTimeParseException e) {
            out.add(new Violation(path, "must be an ISO-8601 duration such as PT30M or P1D"));
        }
    }

    /** Depth-first from the first step: finds cycles and unreachable steps. */
    private static void validateGraph(List<Step> steps, Map<String, List<String>> edges, List<Violation> out) {
        Map<String, Integer> state = new HashMap<>(); // 1 = on the current path, 2 = done
        String start = steps.getFirst().id();
        if (hasCycle(start, edges, state, new ArrayList<>(), out)) {
            return;
        }
        for (int i = 0; i < steps.size(); i++) {
            if (!state.containsKey(steps.get(i).id())) {
                out.add(new Violation("steps[" + i + "]", "unreachable from the first step '" + start + "'"));
            }
        }
    }

    private static boolean hasCycle(String node, Map<String, List<String>> edges, Map<String, Integer> state,
            List<String> path, List<Violation> out) {
        state.put(node, 1);
        path.add(node);
        for (String next : edges.getOrDefault(node, List.of())) {
            Integer s = state.get(next);
            if (s != null && s == 1) {
                List<String> loop = new ArrayList<>(path.subList(path.indexOf(next), path.size()));
                loop.add(next);
                out.add(new Violation("steps", "cycle: " + String.join(" -> ", loop)
                        + ". Workflows must always finish; use a wait step to pause instead of looping"));
                return true;
            }
            if (s == null && hasCycle(next, edges, state, path, out)) {
                return true;
            }
        }
        path.removeLast();
        state.put(node, 2);
        return false;
    }
}
