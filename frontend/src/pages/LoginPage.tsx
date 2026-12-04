import { type FormEvent, useState } from "react";
import { Navigate, useLocation } from "react-router";
import { useAuth } from "../auth/useAuth";
import { Notice } from "../components/ui";

const DEV_USERS = [
  { username: "operator", label: "Operator", hint: "Moves money" },
  { username: "reconciler", label: "Reconciler", hint: "Resolves discrepancies" },
  { username: "auditor", label: "Auditor", hint: "Read-only" },
];

export function LoginPage() {
  const { session, notice, login } = useAuth();
  const location = useLocation();
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  if (session) {
    const from = (location.state as { from?: string } | null)?.from ?? "/accounts";
    return <Navigate to={from} replace />;
  }

  async function onSubmit(e: FormEvent) {
    e.preventDefault();
    setBusy(true);
    setError(null);
    try {
      await login(username, password);
    } catch (err) {
      setError(err instanceof Error ? err.message : "Sign-in failed.");
    } finally {
      setBusy(false);
    }
  }

  return (
    <div className="login">
      <form className="card" onSubmit={onSubmit}>
        <div className="card-body">
          <div>
            <h1>Stratum Ledger</h1>
            <p className="muted" style={{ margin: "4px 0 0" }}>Sign in to the audit portal</p>
          </div>
          {notice && <Notice tone="warning">{notice}</Notice>}
          {error && (
            <div className="notice error" role="alert">
              {error}
            </div>
          )}
          <label className="field">
            <span>Username</span>
            <input value={username} onChange={(e) => setUsername(e.target.value)} autoComplete="username" required autoFocus />
          </label>
          <label className="field">
            <span>Password</span>
            <input
              type="password"
              value={password}
              onChange={(e) => setPassword(e.target.value)}
              autoComplete="current-password"
              required
            />
          </label>
          <button type="submit" disabled={busy}>
            {busy ? "Signing in…" : "Sign in"}
          </button>
          {import.meta.env.DEV && (
            <div className="field">
              <small>Development users (password = username):</small>
              <div className="dev-users">
                {DEV_USERS.map((u) => (
                  <button
                    key={u.username}
                    type="button"
                    className="secondary small"
                    title={u.hint}
                    onClick={() => {
                      setUsername(u.username);
                      setPassword(u.username);
                    }}
                  >
                    {u.label}
                  </button>
                ))}
              </div>
            </div>
          )}
        </div>
      </form>
    </div>
  );
}
