import { type FormEvent, useState } from "react";
import { useNavigate } from "react-router";
import { type SettlementStatus, useImportCsv, useRunMatching, useSettlements } from "../api/queries";
import { useAuth } from "../auth/useAuth";
import {
  Badge,
  Card,
  DateOnly,
  Empty,
  ErrorNotice,
  LoadMore,
  Loading,
  Money,
  Notice,
  PageHeader,
  StatusBadge,
  humanize,
} from "../components/ui";

const TABS: { label: string; statuses: SettlementStatus[] }[] = [
  { label: "Open", statuses: ["DISCREPANCY", "UNMATCHED"] },
  { label: "Discrepancies", statuses: ["DISCREPANCY"] },
  { label: "Unmatched", statuses: ["UNMATCHED"] },
  { label: "Matched", statuses: ["MATCHED"] },
  { label: "Written off", statuses: ["WRITTEN_OFF"] },
  { label: "All", statuses: [] },
];

export function ReconciliationPage() {
  const { hasRole } = useAuth();
  const canReconcile = hasRole("RECONCILER");
  const [tab, setTab] = useState(0);
  const settlements = useSettlements(TABS[tab]!.statuses);
  const run = useRunMatching();
  const navigate = useNavigate();
  const rows = settlements.data?.pages.flatMap((p) => p.items) ?? [];

  return (
    <div className="stack">
      <PageHeader
        title="Reconciliation"
        description="Bank settlements matched against the ledger. Open items need a reviewer."
        actions={
          canReconcile && (
            <button className="secondary" onClick={() => run.mutate()} disabled={run.isPending}>
              {run.isPending ? "Matching…" : "Run matching"}
            </button>
          )
        }
      />
      <ErrorNotice error={run.error} />
      {run.data && (
        <Notice>
          Examined {run.data.examined}: {run.data.matchedByReference} matched by reference, {run.data.matchedByAmountDate} by
          amount and date, {run.data.discrepancies} flagged, {run.data.stillUnmatched} still unmatched.
        </Notice>
      )}

      {canReconcile ? <ImportCard /> : <Notice>Importing and resolving settlements requires the Reconciler role.</Notice>}

      <Card
        title="Settlements"
        actions={
          <div className="tabs" role="tablist">
            {TABS.map((t, i) => (
              <button key={t.label} role="tab" aria-selected={i === tab} className={i === tab ? "active" : ""} onClick={() => setTab(i)}>
                {t.label}
              </button>
            ))}
          </div>
        }
        flush
      >
        {settlements.isPending ? (
          <Loading />
        ) : settlements.isError ? (
          <div className="card-body">
            <ErrorNotice error={settlements.error} />
          </div>
        ) : rows.length === 0 ? (
          <Empty>{tab === 0 ? "Nothing to review. Every settlement is reconciled." : "No settlements here."}</Empty>
        ) : (
          <div className="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>Settled</th>
                  <th>Bank reference</th>
                  <th>Our reference</th>
                  <th className="right">Amount</th>
                  <th>Status</th>
                  <th>Detail</th>
                </tr>
              </thead>
              <tbody>
                {rows.map((s) => (
                  <tr key={s.id} className="clickable" onClick={() => navigate(`/reconciliation/settlements/${s.id}`)}>
                    <td className="muted">
                      <DateOnly value={s.settlementDate} />
                    </td>
                    <td>
                      <code>{s.externalReference}</code>
                      <div className="faint">{s.source}</div>
                    </td>
                    <td>{s.ledgerReference ?? <span className="faint">—</span>}</td>
                    <td className="right">
                      <Money minor={s.amountMinorUnits} currency={s.currency} />
                    </td>
                    <td>
                      <StatusBadge status={s.status} />
                    </td>
                    <td className="muted">
                      {s.discrepancyReason
                        ? humanize(s.discrepancyReason)
                        : s.matchMethod
                          ? `${humanize(s.matchMethod)} match`
                          : s.status === "WRITTEN_OFF"
                            ? "Written off"
                            : "Awaiting ledger posting"}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
        <LoadMore hasNext={settlements.hasNextPage} fetching={settlements.isFetchingNextPage} onClick={() => settlements.fetchNextPage()} />
      </Card>
    </div>
  );
}

const SAMPLE_HEADER = "external_reference,ledger_reference,currency,amount_minor_units,settlement_date";

function ImportCard() {
  const upload = useImportCsv();
  const [source, setSource] = useState("DEMO_BANK");
  const [file, setFile] = useState<File | null>(null);

  function onSubmit(e: FormEvent) {
    e.preventDefault();
    if (file) upload.mutate({ source, file });
  }

  const result = upload.data;
  return (
    <Card title="Import bank settlements" description="Upload a CSV statement. Re-uploading the same file is harmless; duplicates are counted, not re-imported.">
      <form className="stack" onSubmit={onSubmit}>
        <div className="form-grid">
          <label className="field">
            <span>Source</span>
            <input value={source} onChange={(e) => setSource(e.target.value.toUpperCase())} pattern="[A-Z0-9_]{1,50}" required />
            <small>Bank or feed identifier, e.g. DEMO_BANK</small>
          </label>
          <label className="field">
            <span>CSV file</span>
            <input type="file" accept=".csv,text/csv" onChange={(e) => setFile(e.target.files?.[0] ?? null)} required />
            <small>
              Header: <code>{SAMPLE_HEADER}</code>
            </small>
          </label>
        </div>
        <ErrorNotice error={upload.error} />
        <div className="row">
          <button type="submit" disabled={!file || upload.isPending}>
            {upload.isPending ? "Importing…" : "Import and match"}
          </button>
        </div>
      </form>
      {result && (
        <div className="stack" style={{ marginTop: 16 }}>
          <div className="row">
            <Badge tone="success">{result.importResult.acceptedRows} imported</Badge>
            <Badge>{result.importResult.duplicateRows} duplicates</Badge>
            <Badge tone={result.importResult.rejectedRows ? "danger" : "neutral"}>{result.importResult.rejectedRows} rejected</Badge>
            <span className="muted">
              Matching: {result.matching.matchedByReference + result.matching.matchedByAmountDate} matched,{" "}
              {result.matching.discrepancies} flagged, {result.matching.stillUnmatched} unmatched
            </span>
          </div>
          {result.importResult.errors.length > 0 && (
            <div className="table-wrap card">
              <table>
                <thead>
                  <tr>
                    <th>Row</th>
                    <th>Problem</th>
                  </tr>
                </thead>
                <tbody>
                  {result.importResult.errors.map((err) => (
                    <tr key={err.row}>
                      <td className="num">{err.row}</td>
                      <td>{err.message}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </div>
      )}
    </Card>
  );
}
