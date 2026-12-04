import { useQueryClient } from "@tanstack/react-query";
import { type FormEvent, useMemo, useState } from "react";
import { Link } from "react-router";
import { ApiError, type Schemas } from "../api/client";
import { keys, postTransfer, useAccountOptions } from "../api/queries";
import { useAuth } from "../auth/useAuth";
import { Badge, Card, ErrorNotice, Loading, Money, Notice, PageHeader, humanize } from "../components/ui";
import { parseMoney, toApiAmount } from "../lib/money";

interface LogEntry {
  id: number;
  at: Date;
  label: string;
  key: string;
  status: number;
  replayed?: boolean;
  transaction?: Schemas["TransactionResponse"];
  error?: ApiError | Error;
}

/** Account types whose balance grows with debits; the rest grow with credits. */
const DEBIT_NORMAL = new Set(["ASSET", "EXPENSE"]);
const newReference = () => `SIM-${crypto.randomUUID().slice(0, 6).toUpperCase()}`;
let logSeq = 0;

/**
 * Exercises the ledger's guarantees from the browser: idempotent retries, key reuse with a
 * different body, concurrent duplicates, and overdraft protection.
 */
export function TransferPage() {
  const { hasRole } = useAuth();
  const accounts = useAccountOptions();
  const qc = useQueryClient();

  const [debitId, setDebitId] = useState("");
  const [creditId, setCreditId] = useState("");
  const [amount, setAmount] = useState("10.00");
  const [reference, setReference] = useState(newReference);
  const [description, setDescription] = useState("");
  const [key, setKey] = useState(() => crypto.randomUUID());
  const [busy, setBusy] = useState(false);
  const [log, setLog] = useState<LogEntry[]>([]);

  const byId = useMemo(() => new Map(accounts.data?.map((a) => [a.id, a])), [accounts.data]);
  const debit = byId.get(debitId);
  const credit = byId.get(creditId);
  const currency = debit?.currency ?? "GBP";
  const parsed = parseMoney(amount, currency);

  const formError =
    !debit || !credit
      ? "Choose both accounts."
      : debitId === creditId
        ? "Debit and credit accounts must differ."
        : debit.currency !== credit.currency
          ? `Currencies differ (${debit.currency} vs ${credit.currency}); cross-currency postings need FX, which isn't supported.`
          : !parsed.ok
            ? parsed.error
            : parsed.minor === 0n
              ? "Amount must be positive."
              : null;

  function body(minorOverride?: bigint): Schemas["TransferRequest"] {
    const minor = minorOverride ?? (parsed.ok ? parsed.minor : 0n);
    return {
      debitAccountId: debitId,
      creditAccountId: creditId,
      amountMinorUnits: toApiAmount(minor),
      currency,
      referenceCode: reference,
      description: description || undefined,
    };
  }

  async function send(label: string, requests: { key: string; body: Schemas["TransferRequest"] }[]) {
    setBusy(true);
    const results = await Promise.allSettled(requests.map((r) => postTransfer(r.key, r.body)));
    const entries: LogEntry[] = results.map((r, i) => {
      const k = requests[i]!.key;
      const suffix = requests.length > 1 ? ` #${i + 1}` : "";
      if (r.status === "fulfilled") {
        return { id: ++logSeq, at: new Date(), label: label + suffix, key: k, ...r.value };
      }
      const error = r.reason instanceof Error ? r.reason : new Error(String(r.reason));
      return { id: ++logSeq, at: new Date(), label: label + suffix, key: k, status: error instanceof ApiError ? error.status : 0, error };
    });
    setLog((prev) => [...entries.reverse(), ...prev].slice(0, 30));
    await qc.invalidateQueries({ queryKey: keys.accounts });
    setBusy(false);
  }

  function onSubmit(e: FormEvent) {
    e.preventDefault();
    void send("Send", [{ key, body: body() }]);
  }

  function startOver() {
    setKey(crypto.randomUUID());
    setReference(newReference());
  }

  if (!hasRole("OPERATOR")) {
    return (
      <div className="stack">
        <PageHeader title="Transfer simulator" />
        <Notice tone="warning">Posting transfers requires the Operator role. Sign in as an operator to use the simulator.</Notice>
      </div>
    );
  }
  if (accounts.isPending) return <Loading />;
  if (accounts.isError) return <ErrorNotice error={accounts.error} />;

  const disabled = busy || formError !== null;

  return (
    <div className="stack">
      <PageHeader
        title="Transfer simulator"
        description="Post a two-leg transfer, then retry it the ways a flaky network would. The ledger must apply it exactly once."
      />
      <div className="grid-2">
        <Card title="Transfer">
          <form className="stack" onSubmit={onSubmit}>
            <div className="form-grid">
              <AccountSelect label="Debit (money leaves)" value={debitId} onChange={setDebitId} accounts={accounts.data} />
              <AccountSelect label="Credit (money arrives)" value={creditId} onChange={setCreditId} accounts={accounts.data} />
              <label className="field">
                <span>Amount ({currency})</span>
                <input value={amount} onChange={(e) => setAmount(e.target.value)} inputMode="decimal" />
                {debit && parsed.ok && <small>= {parsed.minor.toString()} minor units</small>}
              </label>
              <label className="field">
                <span>Reference</span>
                <input value={reference} onChange={(e) => setReference(e.target.value)} maxLength={64} />
              </label>
              <label className="field full">
                <span>Description (optional)</span>
                <input value={description} onChange={(e) => setDescription(e.target.value)} maxLength={500} />
              </label>
            </div>
            {debit && credit && (
              <small className="muted">
                The debit {DEBIT_NORMAL.has(debit.accountType) ? "increases" : "decreases"} {debit.ownerName}'s{" "}
                {humanize(debit.accountType).toLowerCase()} balance; the credit{" "}
                {DEBIT_NORMAL.has(credit.accountType) ? "decreases" : "increases"} {credit.ownerName}'s{" "}
                {humanize(credit.accountType).toLowerCase()} balance.
              </small>
            )}
            <div className="key-box">
              <span className="faint">Idempotency-Key</span>
              <code title={key}>{key}</code>
              <button type="button" className="secondary small" onClick={startOver} disabled={busy}>
                New key
              </button>
            </div>
            {formError && (debitId || creditId) && <small className="error">{formError}</small>}
            <div className="row">
              <button type="submit" disabled={disabled}>
                Send
              </button>
              <button
                type="button"
                className="secondary"
                disabled={disabled}
                onClick={() => void send("Retry, same key", [{ key, body: body() }])}
                title="What a client does after a timeout: identical request, identical key"
              >
                Retry same key
              </button>
              <button
                type="button"
                className="secondary"
                disabled={disabled}
                onClick={() => void send("5 parallel, same key", Array.from({ length: 5 }, () => ({ key, body: body() })))}
                title="Concurrent duplicates: exactly one should post"
              >
                5× in parallel
              </button>
              <button
                type="button"
                className="secondary"
                disabled={disabled || !parsed.ok}
                onClick={() => void send("Same key, different amount", [{ key, body: body((parsed.ok ? parsed.minor : 0n) + 1n) }])}
                title="Reusing a key for a different request must be refused"
              >
                Change body, same key
              </button>
            </div>
          </form>
        </Card>

        <Card title="Responses" description="Newest first. Replayed responses come from the idempotency store; nothing is posted again.">
          {log.length === 0 ? (
            <p className="muted" style={{ margin: 0 }}>
              Nothing sent yet.
            </p>
          ) : (
            <div className="log">
              {log.map((entry) => (
                <LogRow key={entry.id} entry={entry} />
              ))}
            </div>
          )}
        </Card>
      </div>
    </div>
  );
}

function AccountSelect({ label, value, onChange, accounts }: {
  label: string;
  value: string;
  onChange: (id: string) => void;
  accounts: Schemas["AccountSummary"][];
}) {
  return (
    <label className="field">
      <span>{label}</span>
      <select value={value} onChange={(e) => onChange(e.target.value)}>
        <option value="">Choose an account…</option>
        {accounts.map((a) => (
          <option key={a.id} value={a.id}>
            {a.ownerName} · {humanize(a.accountType)} · {a.currency}
          </option>
        ))}
      </select>
    </label>
  );
}

function LogRow({ entry }: { entry: LogEntry }) {
  const tone = entry.error ? "danger" : entry.replayed ? "accent" : "success";
  return (
    <div className="log-item">
      <Badge tone={tone}>{entry.status || "ERR"}</Badge>
      <div>
        <div>
          <strong>{entry.label}</strong> <span className="faint">· key {entry.key.slice(0, 8)}…</span>
        </div>
        {entry.error ? (
          <ErrorNotice error={entry.error} />
        ) : entry.transaction ? (
          <div className="muted">
            {entry.replayed ? "Replayed original response for " : "Posted "}
            <Link to={`/transactions/${entry.transaction.id}`}>{entry.transaction.referenceCode}</Link>{" "}
            (<code>{entry.transaction.id.slice(0, 8)}</code>) ·{" "}
            <Money
              minor={entry.transaction.entries.find((e) => e.direction === "DEBIT")?.amountMinorUnits ?? 0}
              currency={entry.transaction.currency}
            />
          </div>
        ) : null}
      </div>
      <span className="faint">{entry.at.toLocaleTimeString()}</span>
    </div>
  );
}
