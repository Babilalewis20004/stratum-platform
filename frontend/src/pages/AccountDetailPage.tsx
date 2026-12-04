import { Link, useParams } from "react-router";
import { useAccount, useAccountEntries } from "../api/queries";
import {
  Badge,
  Card,
  DateTime,
  Empty,
  ErrorNotice,
  LoadMore,
  Loading,
  Money,
  PageHeader,
  StatusBadge,
  humanize,
} from "../components/ui";

const NORMAL_SIDE: Record<string, string> = {
  ASSET: "Debit",
  EXPENSE: "Debit",
  LIABILITY: "Credit",
  EQUITY: "Credit",
  REVENUE: "Credit",
};

export function AccountDetailPage() {
  const { id = "" } = useParams();
  const account = useAccount(id);
  const entries = useAccountEntries(id);

  if (account.isPending) return <Loading />;
  if (account.isError) return <ErrorNotice error={account.error} />;
  const a = account.data;
  const lines = entries.data?.pages.flatMap((p) => p.items) ?? [];

  return (
    <div className="stack">
      <PageHeader title={a.ownerName} description={<Link to="/accounts">← All accounts</Link>} />
      <Card>
        <dl className="facts">
          <div>
            <dt>Balance</dt>
            <dd className="balance">
              <Money minor={a.balanceMinorUnits} currency={a.currency} />
            </dd>
          </div>
          <div>
            <dt>Type</dt>
            <dd>
              {humanize(a.accountType)} <span className="faint">· {NORMAL_SIDE[a.accountType]}-normal</span>
            </dd>
          </div>
          <div>
            <dt>Currency</dt>
            <dd>{a.currency}</dd>
          </div>
          <div>
            <dt>Overdraft</dt>
            <dd>{a.allowNegative ? "Allowed" : "Not allowed"}</dd>
          </div>
          <div>
            <dt>Opened</dt>
            <dd>
              <DateTime value={a.createdAt} />
            </dd>
          </div>
          <div>
            <dt>Account ID</dt>
            <dd>
              <code>{a.id}</code>
            </dd>
          </div>
        </dl>
      </Card>

      <Card title="Ledger history" description="Append-only entries, newest first. Effect is the change to this account's balance." flush>
        {entries.isPending ? (
          <Loading />
        ) : entries.isError ? (
          <div className="card-body">
            <ErrorNotice error={entries.error} />
          </div>
        ) : lines.length === 0 ? (
          <Empty>No entries yet.</Empty>
        ) : (
          <div className="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>When</th>
                  <th>Reference</th>
                  <th>Description</th>
                  <th>Side</th>
                  <th className="right">Amount</th>
                  <th className="right">Effect</th>
                  <th>Transaction</th>
                </tr>
              </thead>
              <tbody>
                {lines.map((l) => (
                  <tr key={l.entryId}>
                    <td className="muted">
                      <DateTime value={l.createdAt} />
                    </td>
                    <td>
                      <Link to={`/transactions/${l.transactionId}`}>{l.referenceCode}</Link>
                    </td>
                    <td className="muted">{l.description ?? "—"}</td>
                    <td>
                      <Badge tone="neutral">{humanize(l.direction)}</Badge>
                    </td>
                    <td className="right">
                      <Money minor={l.amountMinorUnits} currency={a.currency} />
                    </td>
                    <td className="right">
                      <Money minor={l.signedAmountMinorUnits} currency={a.currency} signed />
                    </td>
                    <td>
                      <StatusBadge status={l.transactionStatus} />
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
        <LoadMore hasNext={entries.hasNextPage} fetching={entries.isFetchingNextPage} onClick={() => entries.fetchNextPage()} />
      </Card>
    </div>
  );
}
