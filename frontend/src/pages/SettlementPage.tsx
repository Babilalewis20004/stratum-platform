import { type FormEvent, useEffect, useState } from "react";
import { Link, useParams } from "react-router";
import { ApiError, type Schemas } from "../api/client";
import { useManualMatch, useSettlement, useSettlementEvents, useTransaction, useWriteOff } from "../api/queries";
import { useAuth } from "../auth/useAuth";
import {
  Card,
  DateOnly,
  DateTime,
  ErrorNotice,
  Loading,
  Money,
  Notice,
  PageHeader,
  StatusBadge,
  humanize,
} from "../components/ui";

type Settlement = Schemas["Settlement"];

const REASONS: Record<string, string> = {
  AMOUNT_MISMATCH: "The bank's amount differs from the ledger transaction with this reference (often a fee or FX deduction).",
  CURRENCY_MISMATCH: "The bank settled in a different currency from the ledger transaction with this reference.",
  TRANSACTION_REVERSED: "The ledger transaction with this reference was reversed, but the bank still settled it.",
  ALREADY_MATCHED: "The ledger transaction with this reference is already matched to another settlement: possibly a duplicate bank line.",
  AMBIGUOUS: "Several ledger transactions fit equally well, so the engine won't guess.",
};

export function SettlementPage() {
  const { id = "" } = useParams();
  const settlement = useSettlement(id);
  const events = useSettlementEvents(id);
  const { hasRole } = useAuth();

  if (settlement.isPending) return <Loading />;
  if (settlement.isError) return <ErrorNotice error={settlement.error} />;
  const s = settlement.data;
  const open = s.status === "UNMATCHED" || s.status === "DISCREPANCY";

  return (
    <div className="stack">
      <PageHeader
        title={s.externalReference}
        description={<Link to="/reconciliation">← Reconciliation</Link>}
        actions={<StatusBadge status={s.status} />}
      />
      <Card>
        <dl className="facts">
          <div>
            <dt>Bank amount</dt>
            <dd className="balance">
              <Money minor={s.amountMinorUnits} currency={s.currency} />
            </dd>
          </div>
          <div>
            <dt>Settled</dt>
            <dd>
              <DateOnly value={s.settlementDate} />
            </dd>
          </div>
          <div>
            <dt>Source</dt>
            <dd>{s.source}</dd>
          </div>
          <div>
            <dt>Our reference</dt>
            <dd>{s.ledgerReference ?? "—"}</dd>
          </div>
          {s.matchedTransactionId && (
            <div>
              <dt>Matched to</dt>
              <dd>
                <Link to={`/transactions/${s.matchedTransactionId}`}>{s.matchedTransactionId.slice(0, 8)}…</Link>{" "}
                <span className="faint">({humanize(s.matchMethod ?? "")})</span>
              </dd>
            </div>
          )}
          {s.resolvedBy && (
            <div>
              <dt>Resolved by</dt>
              <dd>
                {s.resolvedBy}
                {s.resolvedAt && (
                  <div className="faint">
                    <DateTime value={s.resolvedAt} />
                  </div>
                )}
              </dd>
            </div>
          )}
          <div>
            <dt>Version</dt>
            <dd className="num">{s.version}</dd>
          </div>
        </dl>
        {s.resolutionNote && (
          <p style={{ margin: "16px 0 0" }}>
            <strong>Note:</strong> {s.resolutionNote}
          </p>
        )}
      </Card>

      {s.discrepancyReason && (
        <Notice tone="warning">
          <strong>{humanize(s.discrepancyReason)}</strong>
          <span>{REASONS[s.discrepancyReason]}</span>
        </Notice>
      )}
      {s.candidateTransactionId && <CandidateComparison settlement={s} transactionId={s.candidateTransactionId} />}

      {open && hasRole("RECONCILER") && (
        <div className="grid-2">
          <MatchForm settlement={s} />
          <WriteOffForm settlement={s} />
        </div>
      )}

      <Card title="Audit trail" description="Append-only; nothing here can be edited or deleted.">
        {events.isPending ? (
          <Loading />
        ) : events.isError ? (
          <ErrorNotice error={events.error} />
        ) : (
          <ol className="timeline">
            {events.data.map((e) => (
              <li key={e.id}>
                <span className="dot" />
                <div>
                  <strong>{humanize(e.eventType)}</strong> <span className="meta">by {e.actor}</span>
                  <div className="meta">
                    <DateTime value={e.createdAt} />
                  </div>
                  {e.detail && <div>{e.detail}</div>}
                </div>
              </li>
            ))}
          </ol>
        )}
      </Card>
    </div>
  );
}

function CandidateComparison({ settlement, transactionId }: { settlement: Settlement; transactionId: string }) {
  const tx = useTransaction(transactionId);
  if (tx.isPending) return <Loading label="Loading candidate transaction…" />;
  if (tx.isError) return <ErrorNotice error={tx.error} />;
  const ledgerAmount = tx.data.entries.filter((e) => e.direction === "DEBIT").reduce((sum, e) => sum + e.amountMinorUnits, 0);
  const sameCurrency = tx.data.currency === settlement.currency;
  return (
    <Card title="Bank vs ledger" flush>
      <div className="table-wrap">
        <table>
          <thead>
            <tr>
              <th />
              <th>Reference</th>
              <th>Currency</th>
              <th className="right">Amount</th>
              <th>Status</th>
            </tr>
          </thead>
          <tbody>
            <tr>
              <td className="muted">Bank</td>
              <td>
                <code>{settlement.externalReference}</code>
              </td>
              <td>{settlement.currency}</td>
              <td className="right">
                <Money minor={settlement.amountMinorUnits} currency={settlement.currency} />
              </td>
              <td>
                <StatusBadge status={settlement.status} />
              </td>
            </tr>
            <tr>
              <td className="muted">Ledger</td>
              <td>
                <Link to={`/transactions/${tx.data.id}`}>{tx.data.referenceCode}</Link>
              </td>
              <td>{tx.data.currency}</td>
              <td className="right">
                <Money minor={ledgerAmount} currency={tx.data.currency} />
              </td>
              <td>
                <StatusBadge status={tx.data.status} />
              </td>
            </tr>
            {sameCurrency && (
              <tr>
                <td className="muted">Difference</td>
                <td colSpan={2} />
                <td className="right">
                  <Money minor={settlement.amountMinorUnits - ledgerAmount} currency={settlement.currency} signed />
                </td>
                <td />
              </tr>
            )}
          </tbody>
        </table>
      </div>
    </Card>
  );
}

function MatchForm({ settlement }: { settlement: Settlement }) {
  const match = useManualMatch();
  const [transactionId, setTransactionId] = useState(settlement.candidateTransactionId ?? "");
  const [note, setNote] = useState("");
  useEffect(() => setTransactionId(settlement.candidateTransactionId ?? ""), [settlement.candidateTransactionId]);

  function onSubmit(e: FormEvent) {
    e.preventDefault();
    match.mutate({
      id: settlement.id,
      body: { transactionId: transactionId.trim(), expectedVersion: settlement.version, note: note || undefined },
    });
  }

  return (
    <Card title="Match manually" description="Link this settlement to a ledger transaction. Amount differences need a note.">
      <form className="stack" onSubmit={onSubmit}>
        <label className="field">
          <span>Transaction ID</span>
          <input
            value={transactionId}
            onChange={(e) => setTransactionId(e.target.value)}
            pattern="[0-9a-fA-F\-]{36}"
            placeholder="00000000-0000-0000-0000-000000000000"
            required
          />
          {settlement.candidateTransactionId && <small>Pre-filled with the engine's candidate.</small>}
        </label>
        <label className="field">
          <span>Note</span>
          <textarea value={note} onChange={(e) => setNote(e.target.value)} maxLength={500} placeholder="e.g. £1.50 bank fee deducted" />
        </label>
        <ConflictAwareError error={match.error} />
        <div className="row">
          <button type="submit" disabled={match.isPending}>
            {match.isPending ? "Matching…" : "Match"}
          </button>
          <span className="faint">as of version {settlement.version}</span>
        </div>
      </form>
    </Card>
  );
}

function WriteOffForm({ settlement }: { settlement: Settlement }) {
  const writeOff = useWriteOff();
  const [note, setNote] = useState("");

  function onSubmit(e: FormEvent) {
    e.preventDefault();
    writeOff.mutate({ id: settlement.id, body: { expectedVersion: settlement.version, note } });
  }

  return (
    <Card title="Write off" description="Close an item that will never match, such as a confirmed bank error. A reason is required.">
      <form className="stack" onSubmit={onSubmit}>
        <label className="field">
          <span>Reason</span>
          <textarea value={note} onChange={(e) => setNote(e.target.value)} maxLength={500} required />
        </label>
        <ConflictAwareError error={writeOff.error} />
        <div className="row">
          <button type="submit" className="danger" disabled={writeOff.isPending || !note.trim()}>
            {writeOff.isPending ? "Writing off…" : "Write off"}
          </button>
        </div>
      </form>
    </Card>
  );
}

/** A 409 means someone else changed the item; the page has already refetched the latest version. */
function ConflictAwareError({ error }: { error: unknown }) {
  if (error instanceof ApiError && error.status === 409) {
    return (
      <Notice tone="warning">
        <strong>This item changed while you were looking at it</strong>
        <span>{error.message} The page now shows the latest version; review it and try again.</span>
      </Notice>
    );
  }
  return <ErrorNotice error={error} />;
}
