package com.workflow.definition;

import static org.assertj.core.api.Assertions.assertThat;

import com.workflow.definition.DefinitionValidator.Violation;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

class DefinitionValidatorTest {

    static final JsonMapper json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    static final String REVIEW = """
            {"name": "large-transfer-review",
             "trigger": {"event": "journal.transaction.posted",
                         "when": [{"path": "/entries/0/amountMinorUnits", "op": "gte", "value": 100000}]},
             "steps": [
               {"id": "review", "type": "approval", "timeout": "P1D", "assignee": "reviewer",
                "on": {"approved": "done", "rejected": "reverse", "timeout": "reverse"}},
               {"id": "reverse", "type": "ledger.reverse", "next": "reversed"},
               {"id": "done", "type": "end"},
               {"id": "reversed", "type": "end"}]}""";

    static List<Violation> validate(String definition) {
        return DefinitionValidator.validate(json.readValue(definition, WorkflowDefinition.class));
    }

    @Test
    void acceptsAWellFormedDefinition() {
        assertThat(validate(REVIEW)).isEmpty();
    }

    @Test
    void acceptsBranchesAndWaits() {
        assertThat(validate("""
                {"name": "discrepancy-followup",
                 "trigger": {"event": "settlement.discrepancy_flagged"},
                 "steps": [
                   {"id": "triage", "type": "branch",
                    "cases": [{"when": [{"path": "/reason", "op": "eq", "value": "AMOUNT_MISMATCH"}], "next": "wait"}],
                    "otherwise": "done"},
                   {"id": "wait", "type": "wait", "duration": "PT4H", "next": "done"},
                   {"id": "done", "type": "end"}]}""")).isEmpty();
    }

    @Test
    void reportsEveryProblemWithItsPath() {
        List<Violation> v = validate("""
                {"name": "Bad Name!",
                 "trigger": {"event": "Journal Posted", "when": [{"path": "amount", "op": "gte", "value": "x"}]},
                 "steps": [
                   {"id": "review", "type": "approval", "on": {"approved": "done", "timeout": "done"}, "duration": "PT1H"},
                   {"id": "review", "type": "teleport"},
                   {"id": "done", "type": "end", "next": "review"},
                   {"id": "pause", "type": "wait", "duration": "forever", "next": "nowhere"}]}""");

        assertThat(v).extracting(Violation::path).containsExactlyInAnyOrder(
                "name",
                "trigger.event",
                "trigger.when[0]",
                "steps[1].id",                // duplicate
                "steps[0].duration",          // not allowed on approval
                "steps[0].on.rejected",       // required
                "steps[0].on.timeout",        // only with a timeout
                "steps[1].type",              // unknown type
                "steps[2].next",              // not allowed on end
                "steps[3].duration",          // not ISO-8601
                "steps[3].next");             // dangling reference
    }

    @Test
    void rejectsCycles() {
        List<Violation> v = validate("""
                {"name": "loop", "trigger": {"event": "journal.transaction.posted"},
                 "steps": [
                   {"id": "a", "type": "wait", "duration": "PT1M", "next": "b"},
                   {"id": "b", "type": "approval", "on": {"approved": "done", "rejected": "a"}},
                   {"id": "done", "type": "end"}]}""");
        assertThat(v).singleElement().satisfies(x -> {
            assertThat(x.path()).isEqualTo("steps");
            assertThat(x.message()).startsWith("cycle: a -> b -> a");
        });
    }

    @Test
    void rejectsUnreachableSteps() {
        List<Violation> v = validate("""
                {"name": "orphan", "trigger": {"event": "journal.transaction.posted"},
                 "steps": [
                   {"id": "done", "type": "end"},
                   {"id": "lost", "type": "wait", "duration": "PT1M", "next": "done"}]}""");
        assertThat(v).containsExactly(new Violation("steps[1]", "unreachable from the first step 'done'"));
    }

    @Test
    void ledgerReverseNeedsATransactionTrigger() {
        List<Violation> v = validate("""
                {"name": "wrong", "trigger": {"event": "settlement.matched"},
                 "steps": [{"id": "r", "type": "ledger.reverse", "next": "done"}, {"id": "done", "type": "end"}]}""");
        assertThat(v).extracting(Violation::path).containsExactly("steps[0].type");
    }

    @Test
    void boundsDurationsAndStepCounts() {
        assertThat(validate("""
                {"name": "slow", "trigger": {"event": "journal.transaction.posted"},
                 "steps": [{"id": "w", "type": "wait", "duration": "P365D", "next": "e"}, {"id": "e", "type": "end"}]}"""))
                .extracting(Violation::message).containsExactly("must be positive and at most 90 days");
        assertThat(validate("""
                {"name": "empty", "trigger": {"event": "journal.transaction.posted"}, "steps": []}"""))
                .extracting(Violation::path).containsExactly("steps");
    }
}
