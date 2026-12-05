import { type FormEvent, useState } from "react";
import { Link, useParams } from "react-router";
import { historyTone, isFinal, ledgerTransactionOf, statusTone } from "../api/workflow";
import { useCancelInstance, useHistory, useInstance } from "../api/workflowQueries";
import { TenantGate } from "../components/TenantKey";
import { Badge, Card, DateTime, Empty, ErrorNotice, Loading, Notice, PageHeader, humanize } from "../components/ui";

export function InstancePage() {
  return (
    <TenantGate>
      <InstanceDetail />
    </TenantGate>
  );
}

function InstanceDetail() {
  const { id = "" } = useParams();
  const instance = useInstance(id);
  const live = instance.data !== undefined && !isFinal(instance.data.status);
  const history = useHistory(id, live);

  if (instance.isPending) return <Loading />;
  if (instance.isError) return <ErrorNotice error={instance.error} />;
  const i = instance.data;
  const tx = ledgerTransactionOf(i);

  return (
    <div className="stack">
      <PageHeader
        title={`${i.definitionName} v${i.definitionVersion}`}
        description={
          <>
            <Link to="/workflows">Workflows</Link> · instance <code>{i.id}</code>
          </>
        }
        actions={<Badge tone={statusTone(i.status)}>{humanize(i.status)}</Badge>}
      />
      {i.cancelRequested && (
        <Notice tone="warning">Cancel requested: it stops, and undoes its completed steps, once the running step finishes.</Notice>
      )}
      {i.lastError && !isFinal(i.status) && (
        <Notice tone="warning">
          Retrying <code>{i.currentStep}</code> (try {i.attempts + 1}): {i.lastError}
        </Notice>
      )}
      <Card>
        <dl className="facts">
          <div>
            <dt>Current step</dt>
            <dd>
              <code>{i.currentStep}</code>
            </dd>
          </div>
          <div>
            <dt>Started</dt>
            <dd>
              <DateTime value={i.createdAt} />
            </dd>
          </div>
          <div>
            <dt>{i.completedAt ? "Finished" : "Next run"}</dt>
            <dd>
              {i.completedAt ? <DateTime value={i.completedAt} /> : i.dueAt ? <DateTime value={i.dueAt} /> : "Running now"}
            </dd>
          </div>
          <div>
            <dt>Started by</dt>
            <dd>
              {i.eventType}
              {tx && (
                <>
                  {" · "}
                  <Link to={`/transactions/${tx}`}>ledger transaction</Link>
                </>
              )}
            </dd>
          </div>
        </dl>
      </Card>
      <Card title="Timeline" description={live ? "Live: refreshes every 2 seconds." : undefined}>
        {history.isPending ? (
          <Loading />
        ) : history.isError ? (
          <ErrorNotice error={history.error} />
        ) : history.data.length === 0 ? (
          <Empty>Nothing has happened yet.</Empty>
        ) : (
          <ol className="timeline">
            {history.data.map((h) => (
              <li key={h.id}>
                <span className={`dot ${historyTone(h.kind)}`} aria-hidden />
                <div>
                  <div>
                    <strong>{humanize(h.kind)}</strong> <code className="faint">{h.stepId}</code>
                  </div>
                  {h.detail && <div>{h.detail}</div>}
                  <div className="meta">
                    <DateTime value={h.at} />
                  </div>
                </div>
              </li>
            ))}
          </ol>
        )}
      </Card>
      {!isFinal(i.status) && !i.cancelRequested && i.status !== "COMPENSATING" && <CancelCard id={i.id} />}
    </div>
  );
}

function CancelCard({ id }: { id: string }) {
  const cancel = useCancelInstance(id);
  const [reason, setReason] = useState("");

  function onSubmit(e: FormEvent) {
    e.preventDefault();
    if (window.confirm("Cancel this workflow? Completed ledger transfers are reversed.")) {
      cancel.mutate(reason.trim());
    }
  }

  return (
    <Card title="Cancel" description="Stops the workflow. Steps it completed that moved money are undone first.">
      <form className="row" onSubmit={onSubmit}>
        <label className="field grow">
          <span>Reason (optional)</span>
          <input value={reason} onChange={(e) => setReason(e.target.value)} maxLength={500} />
        </label>
        <button type="submit" className="danger" disabled={cancel.isPending}>
          {cancel.isPending ? "Cancelling…" : "Cancel workflow"}
        </button>
      </form>
      {cancel.isError && <ErrorNotice error={cancel.error} />}
    </Card>
  );
}
