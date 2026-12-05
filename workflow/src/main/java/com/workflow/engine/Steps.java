package com.workflow.engine;

import com.workflow.approval.Approval;
import com.workflow.approval.ApprovalStore;
import com.workflow.definition.Condition;
import com.workflow.definition.WorkflowDefinition;
import tools.jackson.databind.JsonNode;
import com.workflow.definition.WorkflowDefinition.Case;
import com.workflow.definition.WorkflowDefinition.Step;
import com.workflow.engine.InstanceRuntime.Claimed;
import com.workflow.ledger.LedgerClient;
import com.workflow.ledger.LedgerClient.Result;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * What each step type does. Every step is safe to run again: the engine may re-run a step after
 * a crash, so its effects are either idempotent (the approval task, keyed by instance and step)
 * or protected by an idempotency key (the ledger reversal).
 */
@Component
public class Steps {

    private final ApprovalStore approvals;
    private final LedgerClient ledger;

    public Steps(ApprovalStore approvals, LedgerClient ledger) {
        this.approvals = approvals;
        this.ledger = ledger;
    }

    public Outcome run(Claimed c, Instant now) {
        Step step = c.step();
        return switch (step.type()) {
            case "approval" -> approval(c, step, now);
            case "wait" -> waitStep(c, step, now);
            case "branch" -> branch(c, step);
            case "ledger.reverse" -> reverse(c, step);
            case "ledger.transfer" -> transfer(c, step);
            case "fail" -> new Outcome.Fail(step.reason());
            case "end" -> new Outcome.Complete();
            default -> new Outcome.Fail("unknown step type " + step.type());
        };
    }

    private Outcome approval(Claimed c, Step step, Instant now) {
        Instant due = step.timeout() == null ? null : c.stepEnteredAt().plus(Duration.parse(step.timeout()));
        Approval a = approvals.find(c.id(), step.id()).orElse(null);
        if (a == null) {
            a = approvals.open(c.tenantId(), c.id(), step.id(), step.assignee(), due, now);
            return new Outcome.Await(due, "approval " + a.id() + " requested"
                    + (step.assignee() == null ? "" : " from " + step.assignee())
                    + (due == null ? "" : ", due " + due));
        }
        switch (a.status()) {
            case "APPROVED":
                return new Outcome.Advance(step.on().get("approved"), "approved by " + a.decidedBy());
            case "REJECTED":
                return new Outcome.Advance(step.on().get("rejected"), "rejected by " + a.decidedBy());
            case "EXPIRED":
                return new Outcome.Advance(step.on().get("timeout"), "no decision by " + a.dueAt());
            case "PENDING":
                if (due != null && !now.isBefore(due)) {
                    if (approvals.expire(a.id(), now)) {
                        return new Outcome.Advance(step.on().get("timeout"), "no decision by " + due);
                    }
                    return approval(c, step, now); // a decision landed just now: read it
                }
                return new Outcome.Await(due, null);
            default:
                return new Outcome.Fail("approval " + a.id() + " is " + a.status());
        }
    }

    private Outcome waitStep(Claimed c, Step step, Instant now) {
        Instant until = c.stepEnteredAt().plus(Duration.parse(step.duration()));
        return now.isBefore(until)
                ? new Outcome.Sleep(until, "waiting until " + until)
                : new Outcome.Advance(step.next(), "waited " + step.duration());
    }

    private Outcome branch(Claimed c, Step step) {
        for (int i = 0; i < step.cases().size(); i++) {
            Case k = step.cases().get(i);
            if (k.when().stream().allMatch((Condition cond) -> cond.test(c.payload()))) {
                return new Outcome.Advance(k.next(), "case " + (i + 1) + " matched");
            }
        }
        return new Outcome.Advance(step.otherwise(), "no case matched");
    }

    private Outcome reverse(Claimed c, Step step) {
        // The same key on every attempt of this step of this instance, so a retry after a lost
        // response replays the ledger's first answer instead of reversing twice.
        UUID key = key(c, step.id());
        String reference = "WF-" + c.id().toString().substring(0, 8).toUpperCase();
        String description = "Reversed by workflow " + c.definitionName() + " v" + c.definitionVersion()
                + " (instance " + c.id() + ")";
        Result r = ledger.reverse(c.aggregateId(), key, reference, description);
        return switch (r) {
            case Result.Posted ok -> new Outcome.Advance(step.next(), "reversed: ledger transaction " + ok.transactionId());
            case Result.AlreadyReversed ok -> new Outcome.Advance(step.next(), "already reversed by someone else");
            case Result.Refused no -> new Outcome.Fail("ledger refused the reversal (" + no.status() + "): " + no.reason());
            case Result.Unavailable u -> new Outcome.Retry(u.reason(), u.retryAfter());
        };
    }

    private Outcome transfer(Claimed c, Step step) {
        JsonNode debit = step.debit().resolve(c.payload());
        JsonNode credit = step.credit().resolve(c.payload());
        JsonNode amount = step.amount().resolve(c.payload());
        JsonNode currency = (step.currency() != null ? step.currency() : CURRENCY_OF_EVENT).resolve(c.payload());
        // Values read from the event are checked here, at run time: a bad one fails the step.
        UUID from = uuid(debit);
        UUID to = uuid(credit);
        if (from == null || to == null) {
            return new Outcome.Fail("ledger.transfer needs account ids: debit " + step.debit() + " = " + debit
                    + ", credit " + step.credit() + " = " + credit);
        }
        if (!amount.isIntegralNumber() || !amount.canConvertToLong() || amount.asLong() <= 0) {
            return new Outcome.Fail("ledger.transfer needs a positive amount: " + step.amount() + " = " + amount);
        }
        if (!currency.isString() || !currency.asString().matches("[A-Z]{3}")) {
            return new Outcome.Fail("ledger.transfer needs a currency: " + currency);
        }
        String reference = ("WF-" + c.id().toString().substring(0, 8) + "-" + step.id()).toUpperCase();
        String description = "Workflow " + c.definitionName() + " v" + c.definitionVersion() + ", step " + step.id()
                + " (instance " + c.id() + ")";
        Result r = ledger.transfer(key(c, step.id()), from, to, amount.asLong(), currency.asString(),
                reference.length() > 64 ? reference.substring(0, 64) : reference, description);
        return switch (r) {
            case Result.Posted ok -> new Outcome.Advance(step.next(), "transferred " + amount.asLong() + " "
                    + currency.asString() + ": ledger transaction " + ok.transactionId(), Outcome.Undo.reverse(ok.transactionId()));
            case Result.AlreadyReversed ok -> new Outcome.Fail("ledger answered 409 to a transfer");
            case Result.Refused no -> new Outcome.Fail("ledger refused the transfer (" + no.status() + "): " + no.reason());
            case Result.Unavailable u -> new Outcome.Retry(u.reason(), u.retryAfter());
        };
    }

    /**
     * Undoes one recorded step. Its own idempotency key (step id + ":compensate"), so a compensation
     * retried after a crash reverses once; and a transaction already reversed counts as undone.
     */
    public Outcome.Compensated compensate(Claimed c, String stepId, String action, UUID transactionId) {
        if (!"ledger.reverse".equals(action)) {
            return new Outcome.Compensated.Stuck("no way to undo " + action);
        }
        String description = "Compensation: workflow " + c.definitionName() + " v" + c.definitionVersion()
                + " undoing step " + stepId + " (instance " + c.id() + ")";
        String reference = ("WF-" + c.id().toString().substring(0, 8) + "-UNDO-" + stepId).toUpperCase();
        Result r = ledger.reverse(transactionId, key(c, stepId + ":compensate"),
                reference.length() > 64 ? reference.substring(0, 64) : reference, description);
        return switch (r) {
            case Result.Posted ok -> new Outcome.Compensated.Done(
                    "undid " + stepId + ": reversed " + transactionId + " with " + ok.transactionId());
            case Result.AlreadyReversed ok -> new Outcome.Compensated.Done(
                    "undid " + stepId + ": " + transactionId + " was already reversed");
            case Result.Refused no -> new Outcome.Compensated.Stuck(
                    "ledger refused to reverse " + transactionId + " (" + no.status() + "): " + no.reason());
            case Result.Unavailable u -> new Outcome.Compensated.Retry(u.reason(), u.retryAfter());
        };
    }

    /** The same key on every attempt of this step of this instance. */
    static UUID key(Claimed c, String name) {
        return UUID.nameUUIDFromBytes((c.id() + ":" + name).getBytes(StandardCharsets.UTF_8));
    }

    private static UUID uuid(JsonNode n) {
        try {
            return n.isString() ? UUID.fromString(n.asString()) : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static final WorkflowDefinition.Ref CURRENCY_OF_EVENT = new WorkflowDefinition.Ref(null, "/currency");
}
