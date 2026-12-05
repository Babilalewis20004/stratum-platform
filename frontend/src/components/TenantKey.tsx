import { type FormEvent, type ReactNode, useState } from "react";
import { ApiError } from "../api/client";
import { looksLikeApiKey, tenantKeyStore } from "../api/workflow";
import { useCurrentTenant, useTenantKey } from "../api/workflowQueries";
import { Card, ErrorNotice, Loading } from "./ui";

/**
 * Workflow pages act as one tenant at a time, with that tenant's API key. Renders the key form
 * until a key works, then the tenant's name (with "switch") above {@code children}.
 */
export function TenantGate({ children }: { children: ReactNode }) {
  const key = useTenantKey();
  const tenant = useCurrentTenant();

  if (key === null) {
    return <KeyForm />;
  }
  if (tenant.isPending) {
    return <Loading label="Checking the API key…" />;
  }
  if (tenant.isError) {
    const rejected = tenant.error instanceof ApiError && tenant.error.status === 401;
    return (
      <div className="stack">
        {rejected ? (
          <ErrorNotice error={new Error("The workflow engine didn't accept that API key.")} title="Unknown API key" />
        ) : (
          <ErrorNotice error={tenant.error} />
        )}
        <KeyForm />
      </div>
    );
  }
  return (
    <div className="stack">
      <div className="row tenant-bar">
        <span className="muted">Tenant</span>
        <strong>{tenant.data.name}</strong>
        <button className="secondary small" onClick={() => tenantKeyStore.set(null)}>
          Switch tenant
        </button>
      </div>
      {children}
    </div>
  );
}

function KeyForm() {
  const [value, setValue] = useState("");
  const valid = looksLikeApiKey(value);

  function onSubmit(e: FormEvent) {
    e.preventDefault();
    if (valid) tenantKeyStore.set(value);
  }

  return (
    <Card
      title="Tenant API key"
      description="Workflows belong to tenants. Paste a tenant's API key to see its instances and approvals; it stays in this browser tab only."
    >
      <form className="row" onSubmit={onSubmit}>
        <label className="field grow">
          <span>API key</span>
          <input
            value={value}
            onChange={(e) => setValue(e.target.value)}
            placeholder="wf_…"
            autoComplete="off"
            spellCheck={false}
            className="mono"
          />
          <small>Operators create tenants, and see each key once, on the Workflow admin page.</small>
        </label>
        <button type="submit" disabled={!valid}>
          Use key
        </button>
      </form>
    </Card>
  );
}
