import { type FormEvent, useState } from "react";
import { useNavigate } from "react-router";
import type { Schemas } from "../api/client";
import { useAccounts, useCreateAccount } from "../api/queries";
import { useAuth } from "../auth/useAuth";
import { Card, DateTime, Empty, ErrorNotice, LoadMore, Loading, Money, PageHeader, humanize } from "../components/ui";

type AccountType = Schemas["CreateAccountRequest"]["accountType"];
const ACCOUNT_TYPES: { value: AccountType; hint: string }[] = [
  { value: "ASSET", hint: "Debit-normal, e.g. cash at bank" },
  { value: "LIABILITY", hint: "Credit-normal, e.g. customer balances" },
  { value: "EQUITY", hint: "Credit-normal" },
  { value: "REVENUE", hint: "Credit-normal, e.g. fees earned" },
  { value: "EXPENSE", hint: "Debit-normal, e.g. bank charges" },
];
const CURRENCIES = ["GBP", "USD", "EUR", "JPY"];

export function AccountsPage() {
  const { hasRole } = useAuth();
  const [showCreate, setShowCreate] = useState(false);
  const accounts = useAccounts();
  const navigate = useNavigate();
  const rows = accounts.data?.pages.flatMap((p) => p.items) ?? [];

  return (
    <div className="stack">
      <PageHeader
        title="Accounts"
        description="Balances are derived from the immutable journal and shown in each account's normal-balance sign."
        actions={
          hasRole("OPERATOR") && (
            <button onClick={() => setShowCreate((v) => !v)}>{showCreate ? "Close" : "New account"}</button>
          )
        }
      />
      {showCreate && <CreateAccountForm onCreated={() => setShowCreate(false)} />}
      <Card flush>
        {accounts.isPending ? (
          <Loading />
        ) : accounts.isError ? (
          <div className="card-body">
            <ErrorNotice error={accounts.error} />
          </div>
        ) : rows.length === 0 ? (
          <Empty>No accounts yet.</Empty>
        ) : (
          <div className="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>Owner</th>
                  <th>Type</th>
                  <th>Currency</th>
                  <th className="right">Balance</th>
                  <th>Opened</th>
                </tr>
              </thead>
              <tbody>
                {rows.map((a) => (
                  <tr key={a.id} className="clickable" onClick={() => navigate(`/accounts/${a.id}`)}>
                    <td>
                      <strong>{a.ownerName}</strong>
                      {a.allowNegative && <span className="faint"> · may go negative</span>}
                    </td>
                    <td>{humanize(a.accountType)}</td>
                    <td>{a.currency}</td>
                    <td className="right">
                      <Money minor={a.balanceMinorUnits} currency={a.currency} />
                    </td>
                    <td className="muted">
                      <DateTime value={a.createdAt} />
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
        <LoadMore
          hasNext={accounts.hasNextPage}
          fetching={accounts.isFetchingNextPage}
          onClick={() => accounts.fetchNextPage()}
        />
      </Card>
    </div>
  );
}

function CreateAccountForm({ onCreated }: { onCreated: () => void }) {
  const create = useCreateAccount();
  const [ownerName, setOwnerName] = useState("");
  const [accountType, setAccountType] = useState<AccountType>("LIABILITY");
  const [currency, setCurrency] = useState("GBP");
  const [allowNegative, setAllowNegative] = useState(false);

  function onSubmit(e: FormEvent) {
    e.preventDefault();
    create.mutate({ ownerName, accountType, currency, allowNegative }, { onSuccess: onCreated });
  }

  return (
    <Card title="New account">
      <form className="stack" onSubmit={onSubmit}>
        <div className="form-grid">
          <label className="field full">
            <span>Owner name</span>
            <input value={ownerName} onChange={(e) => setOwnerName(e.target.value)} required maxLength={200} />
          </label>
          <label className="field">
            <span>Type</span>
            <select value={accountType} onChange={(e) => setAccountType(e.target.value as AccountType)}>
              {ACCOUNT_TYPES.map((t) => (
                <option key={t.value} value={t.value}>
                  {humanize(t.value)}
                </option>
              ))}
            </select>
            <small>{ACCOUNT_TYPES.find((t) => t.value === accountType)?.hint}</small>
          </label>
          <label className="field">
            <span>Currency</span>
            <select value={currency} onChange={(e) => setCurrency(e.target.value)}>
              {CURRENCIES.map((c) => (
                <option key={c}>{c}</option>
              ))}
            </select>
          </label>
          <label className="checkbox full">
            <input type="checkbox" checked={allowNegative} onChange={(e) => setAllowNegative(e.target.checked)} />
            Allow negative balance (clearing / settlement accounts)
          </label>
        </div>
        <ErrorNotice error={create.error} />
        <div className="row">
          <button type="submit" disabled={create.isPending}>
            {create.isPending ? "Creating…" : "Create account"}
          </button>
        </div>
      </form>
    </Card>
  );
}
