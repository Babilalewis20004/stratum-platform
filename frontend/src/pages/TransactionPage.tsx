import { useMemo, useState } from "react";
import { Link, useParams } from "react-router";
import { useAccountOptions, useReverse, useTransaction } from "../api/queries";
import { useAuth } from "../auth/useAuth";
import {
  Badge,
  Card,
  DateTime,
  ErrorNotice,
  Loading,
  Money,
  Notice,
  PageHeader,
  StatusBadge,
  humanize,
} from "../components/ui";

export function TransactionPage() {
  const { id = "" } = useParams();
  const tx = useTransaction(id);
  const accounts = useAccountOptions();
  const names = useMemo(() => new Map(accounts.data?.map((a) => [a.id, a.ownerName])), [accounts.data]);

  if (tx.isPending) return <Loading />;
  if (tx.isError) return <ErrorNotice error={tx.error} />;
  const t = tx.data;
  const debits = t.entries.filter((e) => e.direction === "DEBIT").reduce((s, e) => s + e.amountMinorUnits, 0);
  const credits = t.entries.filter((e) => e.direction === "CREDIT").reduce((s, e) => s + e.amountMinorUnits, 0);

  return (
    <div className="stack">
      <PageHeader title={t.referenceCode} description={t.description ?? "Journal transaction"} actions={<StatusBadge status={t.status} />} />
      <Card>
        <dl className="facts">
          <div>
            <dt>Amount</dt>
            <dd className="balance">
              <Money minor={debits} currency={t.currency} />
            </dd>
          </div>
          <div>
            <dt>Posted</dt>
            <dd>
              <DateTime value={t.createdAt} />
            </dd>
          </div>
          <div>
            <dt>Balanced</dt>
            <dd>{debits === credits ? <Badge tone="success">Debits = credits</Badge> : <Badge tone="danger">Unbalanced</Badge>}</dd>
          </div>
          <div>
            <dt>Transaction ID</dt>
            <dd>
              <code>{t.id}</code>
            </dd>
          </div>
          {t.reversesTransactionId && (
            <div>
              <dt>Reverses</dt>
              <dd>
                <Link to={`/transactions/${t.reversesTransactionId}`}>{t.reversesTransactionId.slice(0, 8)}…</Link>
              </dd>
            </div>
          )}
        </dl>
      </Card>

      <Card title="Entries" flush>
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>Account</th>
                <th className="right">Debit</th>
                <th className="right">Credit</th>
              </tr>
            </thead>
            <tbody>
              {t.entries.map((e) => (
                <tr key={e.id}>
                  <td>
                    <Link to={`/accounts/${e.accountId}`}>{names.get(e.accountId) ?? e.accountId.slice(0, 8)}</Link>
                  </td>
                  <td className="right">{e.direction === "DEBIT" && <Money minor={e.amountMinorUnits} currency={t.currency} />}</td>
                  <td className="right">{e.direction === "CREDIT" && <Money minor={e.amountMinorUnits} currency={t.currency} />}</td>
                </tr>
              ))}
              <tr>
                <td className="muted">Total</td>
                <td className="right">
                  <strong>
                    <Money minor={debits} currency={t.currency} />
                  </strong>
                </td>
                <td className="right">
                  <strong>
                    <Money minor={credits} currency={t.currency} />
                  </strong>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </Card>

      {t.status === "REVERSED" ? (
        <Notice>This transaction has been reversed by a later mirror-image transaction. Ledger entries are never edited or deleted.</Notice>
      ) : t.reversesTransactionId ? (
        <Notice>This is a reversal. To undo it, post a new transaction.</Notice>
      ) : (
        <ReverseCard transactionId={t.id} reference={t.referenceCode} />
      )}
    </div>
  );
}

function ReverseCard({ transactionId, reference }: { transactionId: string; reference: string }) {
  const { hasRole } = useAuth();
  const reverse = useReverse(transactionId);
  // One key per reversal attempt: a double-click or network retry can't reverse twice.
  const [key] = useState(() => crypto.randomUUID());
  const [confirming, setConfirming] = useState(false);

  if (!hasRole("OPERATOR")) {
    return null;
  }
  return (
    <Card
      title="Reverse transaction"
      description={`Posts a mirror-image transaction (REV-${reference}) and marks this one REVERSED. Fails if the funds have already moved on.`}
    >
      <div className="stack">
        <ErrorNotice error={reverse.error} />
        <div className="row">
          {!confirming ? (
            <button className="secondary" onClick={() => setConfirming(true)}>
              Reverse…
            </button>
          ) : (
            <>
              <button
                className="danger"
                disabled={reverse.isPending}
                onClick={() => reverse.mutate({ key, body: {} })}
              >
                {reverse.isPending ? "Reversing…" : "Confirm reversal"}
              </button>
              <button className="secondary" onClick={() => setConfirming(false)}>
                Cancel
              </button>
              <span className="faint">
                Idempotency-Key <code>{key.slice(0, 8)}…</code>
              </span>
            </>
          )}
        </div>
        {reverse.data && (
          <Notice>
            Reversed by <Link to={`/transactions/${reverse.data.id}`}>{reverse.data.referenceCode}</Link> ·{" "}
            {humanize(reverse.data.status)}
          </Notice>
        )}
      </div>
    </Card>
  );
}
