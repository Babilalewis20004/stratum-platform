import { type FormEvent, useState } from "react";
import { useNavigate } from "react-router";
import type { CreatedTenant, DeadLetter, TenantUsage } from "../api/workflow";
import { tenantKeyStore } from "../api/workflow";
import { useCreateTenant, useDeadLetters, useReplay, useReplayAll, useSetQuota, useTenants } from "../api/workflowQueries";
import { useAuth } from "../auth/useAuth";
import { Badge, Card, DateTime, Empty, ErrorNotice, Loading, Notice, PageHeader } from "../components/ui";

/** Operator view of the workflow engine: tenants and their quotas, and the dead-letter topic. */
export function WorkflowAdminPage() {
  const { hasRole } = useAuth();
  if (!hasRole("OPERATOR")) {
    return (
      <div className="stack">
        <PageHeader title="Workflow admin" />
        <Notice tone="warning">This page is for operators: the workflow engine accepts ledger tokens with the OPERATOR role.</Notice>
      </div>
    );
  }
  return (
    <div className="stack">
      <PageHeader
        title="Workflow admin"
        description="Tenants of the workflow engine, how much each may run at once, and events the engine could not process."
      />
      <Tenants />
      <DeadLetters />
    </div>
  );
}

function Tenants() {
  const tenants = useTenants();
  const [created, setCreated] = useState<CreatedTenant | null>(null);

  return (
    <Card
      flush
      title="Tenants"
      description="Running and due are live counts. Each tenant runs at most its quota of instances at once; due instances wait their turn, and tenants take turns."
    >
      <div className="card-body">
        <CreateTenant onCreated={setCreated} />
        {created && <NewKey tenant={created} onDone={() => setCreated(null)} />}
      </div>
      {tenants.isPending ? (
        <Loading />
      ) : tenants.isError ? (
        <div className="card-body">
          <ErrorNotice error={tenants.error} />
        </div>
      ) : tenants.data.length === 0 ? (
        <Empty>No tenants yet.</Empty>
      ) : (
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>Tenant</th>
                <th className="right">Running</th>
                <th className="right">Due</th>
                <th>Quota</th>
                <th>Since</th>
              </tr>
            </thead>
            <tbody>
              {tenants.data.map((t) => (
                <tr key={t.id}>
                  <td>
                    <strong>{t.name}</strong>
                  </td>
                  <td className="right num">
                    {t.running}
                    {t.running >= t.maxConcurrent && (
                      <>
                        {" "}
                        <Badge tone="warning">at quota</Badge>
                      </>
                    )}
                  </td>
                  <td className="right num">{t.due}</td>
                  <td>
                    <QuotaEditor tenant={t} />
                  </td>
                  <td className="muted">
                    <DateTime value={t.createdAt} />
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </Card>
  );
}

function CreateTenant({ onCreated }: { onCreated: (t: CreatedTenant) => void }) {
  const create = useCreateTenant();
  const [name, setName] = useState("");

  function onSubmit(e: FormEvent) {
    e.preventDefault();
    create.mutate(name.trim(), {
      onSuccess: (t) => {
        setName("");
        onCreated(t);
      },
    });
  }

  return (
    <form className="stack" onSubmit={onSubmit}>
      <div className="row">
        <label className="field grow">
          <span>New tenant</span>
          <input value={name} onChange={(e) => setName(e.target.value)} maxLength={100} pattern="[A-Za-z0-9][A-Za-z0-9 ._\-]*" required />
        </label>
        <button type="submit" disabled={create.isPending || !name.trim()}>
          {create.isPending ? "Creating…" : "Create tenant"}
        </button>
      </div>
      {create.isError && <ErrorNotice error={create.error} />}
    </form>
  );
}

function NewKey({ tenant, onDone }: { tenant: CreatedTenant; onDone: () => void }) {
  const navigate = useNavigate();
  return (
    <div className="stack" style={{ marginTop: 14 }}>
      <Notice tone="warning">
        <strong>{tenant.name}</strong>'s API key is shown once; only its hash is stored. Give it to the tenant now.
      </Notice>
      <div className="key-box">
        <code>{tenant.apiKey}</code>
        <button className="secondary small" onClick={() => void navigator.clipboard?.writeText(tenant.apiKey)}>
          Copy
        </button>
        <button
          className="small"
          onClick={() => {
            tenantKeyStore.set(tenant.apiKey);
            onDone();
            navigate("/workflows");
          }}
        >
          Use in portal
        </button>
      </div>
    </div>
  );
}

function QuotaEditor({ tenant }: { tenant: TenantUsage }) {
  const setQuota = useSetQuota();
  const [value, setValue] = useState<string | null>(null);
  const editing = value !== null;
  const n = Number(value);
  const valid = Number.isInteger(n) && n >= 1 && n <= 1000;

  if (!editing) {
    return (
      <span className="row">
        <span className="num">{tenant.maxConcurrent}</span>
        <button className="link" onClick={() => setValue(String(tenant.maxConcurrent))}>
          change
        </button>
      </span>
    );
  }
  return (
    <form
      className="decision"
      onSubmit={(e) => {
        e.preventDefault();
        if (valid) setQuota.mutate({ id: tenant.id, maxConcurrent: n }, { onSuccess: () => setValue(null) });
      }}
    >
      <input
        aria-label={`Quota for ${tenant.name}`}
        type="number"
        min={1}
        max={1000}
        value={value}
        onChange={(e) => setValue(e.target.value)}
        style={{ width: 90, minWidth: 0 }}
      />
      <button className="small" type="submit" disabled={!valid || setQuota.isPending}>
        Save
      </button>
      <button className="small secondary" type="button" onClick={() => setValue(null)}>
        Cancel
      </button>
      {setQuota.isError && <ErrorNotice error={setQuota.error} />}
    </form>
  );
}

function DeadLetters() {
  const letters = useDeadLetters();
  const replay = useReplay();
  const replayAll = useReplayAll();
  const fresh = letters.data?.filter((d) => d.replays === 0).length ?? 0;

  return (
    <Card
      flush
      title="Dead letters"
      description="Ledger events the engine could not process, parked with the reason. Replay one once its cause is fixed: the engine processes each event once, so a replay of an event that already went through does nothing."
      actions={
        <>
          <button className="secondary small" onClick={() => void letters.refetch()} disabled={letters.isFetching}>
            Refresh
          </button>
          <button
            className="small"
            disabled={fresh === 0 || replayAll.isPending}
            onClick={() => {
              if (window.confirm(`Replay ${fresh} parked event(s) that were never replayed?`)) replayAll.mutate();
            }}
          >
            Replay all new ({fresh})
          </button>
        </>
      }
    >
      {(replay.isError || replayAll.isError) && (
        <div className="card-body">
          <ErrorNotice error={replay.error ?? replayAll.error} />
        </div>
      )}
      {replayAll.isSuccess && (
        <div className="card-body">
          <Notice>Replayed {replayAll.data.replayed.length} event(s).</Notice>
        </div>
      )}
      {letters.isPending ? (
        <Loading label="Reading the dead-letter topic…" />
      ) : letters.isError ? (
        <div className="card-body">
          <ErrorNotice error={letters.error} />
        </div>
      ) : letters.data.length === 0 ? (
        <Empty>Nothing is parked.</Empty>
      ) : (
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>Parked</th>
                <th>Event</th>
                <th>Why</th>
                <th>Replays</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {letters.data.map((d) => (
                <DeadLetterRow
                  key={`${d.partition}@${d.offset}`}
                  letter={d}
                  busy={replay.isPending}
                  onReplay={(force) => replay.mutate({ partition: d.partition, offset: d.offset, force })}
                />
              ))}
            </tbody>
          </table>
        </div>
      )}
    </Card>
  );
}

function DeadLetterRow({ letter: d, busy, onReplay }: { letter: DeadLetter; busy: boolean; onReplay: (force: boolean) => void }) {
  return (
    <tr>
      <td className="muted">
        <DateTime value={d.parkedAt} />
        <div className="faint mono">
          {d.partition}@{d.offset}
        </div>
      </td>
      <td>
        {d.eventType ?? <span className="faint">unreadable</span>}
        {d.eventId && <div className="faint mono">{d.eventId.slice(0, 8)}</div>}
      </td>
      <td className="wrap-anywhere">
        {d.reason ?? <span className="faint">no reason recorded</span>}
        {d.exception && <div className="faint mono">{d.exception.split(".").pop()}</div>}
      </td>
      <td>
        {d.replays === 0 ? (
          <span className="faint">never</span>
        ) : (
          <>
            <span className="num">{d.replays}</span>
            {d.lastReplayedBy && <span className="muted"> · last by {d.lastReplayedBy}</span>}
          </>
        )}
      </td>
      <td className="right">
        {d.replays === 0 ? (
          <button className="small" disabled={busy} onClick={() => onReplay(false)}>
            Replay
          </button>
        ) : (
          <button
            className="small secondary"
            disabled={busy}
            onClick={() => {
              if (window.confirm("This event was replayed before. Replay it again?")) onReplay(true);
            }}
          >
            Replay again
          </button>
        )}
      </td>
    </tr>
  );
}
