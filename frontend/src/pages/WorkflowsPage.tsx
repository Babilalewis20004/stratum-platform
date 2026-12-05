import { useState } from "react";
import { useNavigate } from "react-router";
import type { InstanceStatus } from "../api/workflow";
import { statusTone } from "../api/workflow";
import { useInstances } from "../api/workflowQueries";
import { TenantGate } from "../components/TenantKey";
import { Badge, Card, DateTime, Empty, ErrorNotice, LoadMore, Loading, PageHeader, ShortId, humanize } from "../components/ui";

const FILTERS: { label: string; status: InstanceStatus | null }[] = [
  { label: "All", status: null },
  { label: "Running", status: "RUNNING" },
  { label: "Waiting", status: "WAITING" },
  { label: "Compensating", status: "COMPENSATING" },
  { label: "Completed", status: "COMPLETED" },
  { label: "Failed", status: "FAILED" },
  { label: "Cancelled", status: "CANCELLED" },
];

export function WorkflowsPage() {
  return (
    <div className="stack">
      <PageHeader
        title="Workflows"
        description="Instances the workflow engine started from ledger events, newest first. Refreshes every few seconds."
      />
      <TenantGate>
        <InstanceList />
      </TenantGate>
    </div>
  );
}

function InstanceList() {
  const [status, setStatus] = useState<InstanceStatus | null>(null);
  const instances = useInstances(status);
  const navigate = useNavigate();
  const rows = instances.data?.pages.flatMap((p) => p.items) ?? [];

  return (
    <Card
      flush
      title={
        <div className="tabs" role="tablist" aria-label="Status">
          {FILTERS.map((f) => (
            <button
              key={f.label}
              role="tab"
              aria-selected={status === f.status}
              className={status === f.status ? "active" : ""}
              onClick={() => setStatus(f.status)}
            >
              {f.label}
            </button>
          ))}
        </div>
      }
    >
      {instances.isPending ? (
        <Loading />
      ) : instances.isError ? (
        <div className="card-body">
          <ErrorNotice error={instances.error} />
        </div>
      ) : rows.length === 0 ? (
        <Empty>No instances{status ? ` that are ${humanize(status).toLowerCase()}` : ""}.</Empty>
      ) : (
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>Instance</th>
                <th>Workflow</th>
                <th>Status</th>
                <th>Step</th>
                <th>Started by</th>
                <th>Started</th>
              </tr>
            </thead>
            <tbody>
              {rows.map((i) => (
                <tr key={i.id} className="clickable" onClick={() => navigate(`/workflows/${i.id}`)}>
                  <td>
                    <ShortId id={i.id} />
                  </td>
                  <td>
                    <strong>{i.definitionName}</strong> <span className="faint">v{i.definitionVersion}</span>
                  </td>
                  <td>
                    <Badge tone={statusTone(i.status)}>{humanize(i.status)}</Badge>
                    {i.attempts > 0 && <span className="faint"> · try {i.attempts + 1}</span>}
                  </td>
                  <td>
                    <code>{i.currentStep}</code>
                  </td>
                  <td className="muted">{i.eventType}</td>
                  <td className="muted">
                    <DateTime value={i.createdAt} />
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      <LoadMore
        hasNext={instances.hasNextPage}
        fetching={instances.isFetchingNextPage}
        onClick={() => instances.fetchNextPage()}
      />
    </Card>
  );
}
