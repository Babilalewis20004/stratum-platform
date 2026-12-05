package com.workflow.engine;

import com.workflow.approval.Approval;
import com.workflow.approval.ApprovalStore;
import com.workflow.definition.Condition;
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
        UUID key = UUID.nameUUIDFromBytes((c.id() + ":" + step.id()).getBytes(StandardCharsets.UTF_8));
        String reference = "WF-" + c.id().toString().substring(0, 8).toUpperCase();
        String description = "Reversed by workflow " + c.definitionName() + " v" + c.definitionVersion()
                + " (instance " + c.id() + ")";
        Result r = ledger.reverse(c.aggregateId(), key, reference, description);
        return switch (r) {
            case Result.Reversed ok -> new Outcome.Advance(step.next(), "reversed: ledger transaction " + ok.reversalId());
            case Result.AlreadyReversed ok -> new Outcome.Advance(step.next(), "already reversed by someone else");
            case Result.Refused no -> new Outcome.Fail("ledger refused the reversal (" + no.status() + "): " + no.reason());
            case Result.Unavailable u -> new Outcome.Retry(u.reason(), u.retryAfter());
        };
    }
}
