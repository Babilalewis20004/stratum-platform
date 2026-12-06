import { NavLink, Navigate, Outlet, useLocation } from "react-router";
import { useAuth } from "../auth/useAuth";
import { humanize } from "./ui";

export function Layout() {
  const { session, logout, hasRole } = useAuth();
  const location = useLocation();

  if (!session) {
    return <Navigate to="/login" replace state={{ from: location.pathname }} />;
  }

  return (
    <div className="shell">
      <aside className="sidebar">
        <div className="brand">
          Stratum Ledger
          <span>Audit portal</span>
        </div>
        <nav className="nav" aria-label="Main">
          <NavLink to="/accounts">Accounts</NavLink>
          <NavLink to="/transfers">Transfer simulator</NavLink>
          <NavLink to="/reconciliation">Reconciliation</NavLink>
          <NavLink to="/rate-limits">Rate limits</NavLink>
          <div className="nav-section">Workflows</div>
          <NavLink to="/workflows">Instances</NavLink>
          <NavLink to="/approvals">Approvals</NavLink>
          {hasRole("OPERATOR") && <NavLink to="/workflow-admin">Workflow admin</NavLink>}
          <div className="nav-section">Labelling</div>
          {hasRole("OPERATOR") && <NavLink to="/labelling" end>Projects</NavLink>}
          <NavLink to="/labelling/work">Label</NavLink>
        </nav>
        <div className="sidebar-footer">
          <div>
            <div className="who">{session.username}</div>
            <div className="faint">{session.roles.map(humanize).join(", ")}</div>
          </div>
          <button className="ghost" onClick={logout}>
            Sign out
          </button>
        </div>
      </aside>
      <main className="main">
        <Outlet />
      </main>
    </div>
  );
}
