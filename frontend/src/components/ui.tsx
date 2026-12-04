import type { ReactNode } from "react";
import { ApiError } from "../api/client";
import { formatMoney } from "../lib/money";

export function Money({ minor, currency, signed = false }: { minor: number; currency: string; signed?: boolean }) {
  const cls = signed ? (minor > 0 ? "positive" : minor < 0 ? "negative" : "") : "";
  const text = formatMoney(minor, currency);
  return <span className={`num ${cls}`}>{signed && minor > 0 ? `+${text}` : text}</span>;
}

type Tone = "success" | "warning" | "danger" | "accent" | "neutral";

export function Badge({ tone = "neutral", children }: { tone?: Tone; children: ReactNode }) {
  return <span className={`badge ${tone === "neutral" ? "" : tone}`}>{children}</span>;
}

const STATUS_TONES: Record<string, Tone> = {
  POSTED: "success",
  REVERSED: "danger",
  MATCHED: "success",
  DISCREPANCY: "warning",
  UNMATCHED: "neutral",
  WRITTEN_OFF: "accent",
};

export function StatusBadge({ status }: { status: string }) {
  return <Badge tone={STATUS_TONES[status] ?? "neutral"}>{humanize(status)}</Badge>;
}

export function humanize(code: string): string {
  const s = code.replaceAll("_", " ").toLowerCase();
  return s.charAt(0).toUpperCase() + s.slice(1);
}

/** First 8 chars of a UUID with the full value on hover. */
export function ShortId({ id }: { id: string }) {
  return (
    <code title={id} className="mono">
      {id.slice(0, 8)}
    </code>
  );
}

const dateTime = new Intl.DateTimeFormat("en-GB", { dateStyle: "medium", timeStyle: "short" });
const dateOnly = new Intl.DateTimeFormat("en-GB", { dateStyle: "medium", timeZone: "UTC" });

export function DateTime({ value }: { value: string }) {
  return <time dateTime={value}>{dateTime.format(new Date(value))}</time>;
}

export function DateOnly({ value }: { value: string }) {
  return <time dateTime={value}>{dateOnly.format(new Date(`${value}T00:00:00Z`))}</time>;
}

export function PageHeader({ title, description, actions }: { title: string; description?: ReactNode; actions?: ReactNode }) {
  return (
    <div className="page-header">
      <div>
        <h1>{title}</h1>
        {description && <p>{description}</p>}
      </div>
      {actions && <div className="row">{actions}</div>}
    </div>
  );
}

export function Card({ title, description, actions, children, flush = false }: {
  title?: ReactNode;
  description?: ReactNode;
  actions?: ReactNode;
  children: ReactNode;
  flush?: boolean;
}) {
  return (
    <section className="card">
      {(title || actions) && (
        <div className="card-header">
          <div>
            {title && <h2>{title}</h2>}
            {description && <p>{description}</p>}
          </div>
          {actions && <div className="row">{actions}</div>}
        </div>
      )}
      {flush ? children : <div className="card-body">{children}</div>}
    </section>
  );
}

/** Renders an API problem (or any error) in plain language. */
export function ErrorNotice({ error, title }: { error: unknown; title?: string }) {
  if (!error) return null;
  let heading = title ?? "Something went wrong";
  let detail = error instanceof Error ? error.message : String(error);
  const reference = error instanceof ApiError ? error.requestId : undefined;
  if (error instanceof ApiError) {
    heading = title ?? error.title;
    detail = error.detail ?? `The server returned HTTP ${error.status}.`;
    if (error.status === 403) {
      heading = "Not allowed";
      detail = "Your role doesn't permit this action.";
    }
  }
  return (
    <div className="notice error" role="alert">
      <strong>{heading}</strong>
      <span>{detail}</span>
      {reference && (
        <small className="reference">
          Reference <code>{reference}</code>
        </small>
      )}
    </div>
  );
}

export function Notice({ tone = "info", children }: { tone?: "info" | "warning"; children: ReactNode }) {
  return <div className={`notice ${tone}`}>{children}</div>;
}

export function Loading({ label = "Loading…" }: { label?: string }) {
  return <div className="loading">{label}</div>;
}

export function Empty({ children }: { children: ReactNode }) {
  return <div className="empty">{children}</div>;
}

export function LoadMore({ hasNext, fetching, onClick }: { hasNext: boolean; fetching: boolean; onClick: () => void }) {
  if (!hasNext) return null;
  return (
    <div className="table-footer">
      <button className="secondary" onClick={onClick} disabled={fetching}>
        {fetching ? "Loading…" : "Load more"}
      </button>
    </div>
  );
}
