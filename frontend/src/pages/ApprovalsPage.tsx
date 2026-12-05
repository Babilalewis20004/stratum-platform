import { useState } from "react";
import { Link } from "react-router";
import type { Approval, ApprovalStatus } from "../api/workflow";
import { statusTone } from "../api/workflow";
import { useApprovals, useDecide } from "../api/workflowQueries";
import { useAuth } from "../auth/useAuth";
import { TenantGate } from "../components/TenantKey";
import { Badge, Card, DateTime, Empty, ErrorNotice, Loading, PageHeader, ShortId, humanize } from "../components/ui";

const VIEWS: { label: string; status: ApprovalStatus | null }[] = [
  { label: "Waiting for a decision", status: "PENDING" },
  { label: "All", status: null },
];

export function ApprovalsPage() {
  return (
    <div className="stack">
      <PageHeader
        title="Approvals"
        description="Workflow steps waiting for a person. A decision resumes the workflow at once; it is recorded under your name."
      />
      <TenantGate>
        <ApprovalInbox />
      </TenantGate>
    </div>
  );
}

function ApprovalInbox() {
  const [status, setStatus] = useState<ApprovalStatus | null>("PENDING");
  const approvals = useApprovals(status);

  return (
    <Card
      flush
      title={
        <div className="tabs" role="tablist" aria-label="Approvals">
          {VIEWS.map((v) => (
            <button
              key={v.label}
              role="tab"
              aria-selected={status === v.status}
              className={status === v.status ? "active" : ""}
              onClick={() => setStatus(v.status)}
            >
              {v.label}
            </button>
          ))}
        </div>
      }
    >
      {approvals.isPending ? (
        <Loading />
      ) : approvals.isError ? (
        <div className="card-body">
          <ErrorNotice error={approvals.error} />
        </div>
      ) : approvals.data.length === 0 ? (
        <Empty>{status === "PENDING" ? "Nothing is waiting for a decision." : "No approvals yet."}</Empty>
      ) : (
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>Step</th>
                <th>Instance</th>
                <th>For</th>
                <th>Asked</th>
                <th>Times out</th>
                <th>Decision</th>
              </tr>
            </thead>
            <tbody>
              {approvals.data.map((a) => (
                <tr key={a.id}>
                  <td>
                    <code>{a.stepId}</code>
                  </td>
                  <td>
                    <Link to={`/workflows/${a.instanceId}`}>
                      <ShortId id={a.instanceId} />
                    </Link>
                  </td>
                  <td>{a.assignee ? humanize(a.assignee) : <span className="faint">anyone</span>}</td>
                  <td className="muted">
                    <DateTime value={a.createdAt} />
                  </td>
                  <td className="muted">{a.dueAt ? <DateTime value={a.dueAt} /> : "never"}</td>
                  <td>{a.status === "PENDING" ? <Decide approval={a} /> : <Decided approval={a} />}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </Card>
  );
}

function Decide({ approval }: { approval: Approval }) {
  const { session } = useAuth();
  const decide = useDecide();
  const [comment, setComment] = useState("");
  const send = (decision: "approve" | "reject") =>
    decide.mutate({ id: approval.id, decision, decidedBy: session?.username ?? "portal", comment: comment.trim() });

  return (
    <div className="stack">
      <div className="decision">
        <input
          aria-label="Comment"
          placeholder="Comment (optional)"
          value={comment}
          maxLength={500}
          onChange={(e) => setComment(e.target.value)}
        />
        <button className="small" disabled={decide.isPending} onClick={() => send("approve")}>
          Approve
        </button>
        <button className="small danger" disabled={decide.isPending} onClick={() => send("reject")}>
          Reject
        </button>
      </div>
      {decide.isError && <ErrorNotice error={decide.error} />}
    </div>
  );
}

function Decided({ approval }: { approval: Approval }) {
  return (
    <div>
      <Badge tone={statusTone(approval.status)}>{humanize(approval.status)}</Badge>
      {approval.decidedBy && <span className="muted"> by {approval.decidedBy}</span>}
      {approval.comment && <div className="faint">“{approval.comment}”</div>}
    </div>
  );
}
