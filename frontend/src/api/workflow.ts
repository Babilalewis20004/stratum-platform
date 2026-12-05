/**
 * The workflow engine's API, reached through the portal's /wf/ proxy. Two kinds of credential:
 *  - tenant endpoints (/api/v1/...) take the tenant's API key, which an operator pastes into
 *    the portal; it is kept in sessionStorage like the ledger session, never in localStorage;
 *  - operator endpoints (/admin/...) take the ledger session's own token: the engine accepts
 *    the ledger's tokens that carry the OPERATOR role.
 * Types are written by hand: the engine publishes no OpenAPI document.
 */
import { authStore } from "../auth/authStore";
import { ApiError } from "./client";

export const WORKFLOW_BASE = "/wf";

export type InstanceStatus = "PENDING" | "RUNNING" | "WAITING" | "COMPENSATING" | "COMPLETED" | "FAILED" | "CANCELLED";

export interface Instance {
  id: string;
  definitionName: string;
  definitionVersion: number;
  status: InstanceStatus;
  currentStep: string;
  eventId: string;
  eventType: string;
  aggregateId: string;
  dueAt: string | null;
  attempts: number;
  lastError: string | null;
  cancelRequested: boolean;
  createdAt: string;
  updatedAt: string;
  completedAt: string | null;
}

export interface HistoryEntry {
  id: number;
  stepId: string;
  kind: string;
  detail: string | null;
  at: string;
}

export interface InstancePage {
  items: Instance[];
  nextCursor: string | null;
}

export type ApprovalStatus = "PENDING" | "APPROVED" | "REJECTED" | "EXPIRED" | "CANCELLED";

export interface Approval {
  id: string;
  instanceId: string;
  stepId: string;
  assignee: string | null;
  status: ApprovalStatus;
  dueAt: string | null;
  decidedBy: string | null;
  comment: string | null;
  createdAt: string;
  decidedAt: string | null;
}

export interface Tenant {
  id: string;
  name: string;
  createdAt: string;
}

export interface TenantUsage {
  id: string;
  name: string;
  maxConcurrent: number;
  running: number;
  due: number;
  createdAt: string;
}

export interface CreatedTenant extends Tenant {
  apiKey: string;
}

export interface DeadLetter {
  partition: number;
  offset: number;
  key: string | null;
  parkedAt: string;
  originalTopic: string | null;
  originalPartition: number | null;
  originalOffset: number | null;
  exception: string | null;
  reason: string | null;
  eventId: string | null;
  eventType: string | null;
  replays: number;
  lastReplayedBy: string | null;
}

export interface Replayed {
  partition: number;
  offset: number;
  eventId: string | null;
  toTopic: string;
  toPartition: number;
  toOffset: number;
}

// --- the tenant key ---------------------------------------------------------------------

const KEY_STORAGE = "workflow.tenantKey";
const keyListeners = new Set<() => void>();

function readKey(): string | null {
  try {
    return typeof sessionStorage === "undefined" ? null : sessionStorage.getItem(KEY_STORAGE);
  } catch {
    return null;
  }
}

let tenantKey: string | null = readKey();

export const tenantKeyStore = {
  subscribe(listener: () => void) {
    keyListeners.add(listener);
    return () => keyListeners.delete(listener);
  },
  get(): string | null {
    return tenantKey;
  },
  set(key: string | null) {
    const trimmed = key?.trim() || null;
    tenantKey = trimmed;
    if (trimmed) {
      sessionStorage.setItem(KEY_STORAGE, trimmed);
    } else {
      sessionStorage.removeItem(KEY_STORAGE);
    }
    keyListeners.forEach((l) => l());
  },
};

/** API keys look like wf_ followed by URL-safe base64. */
export function looksLikeApiKey(key: string): boolean {
  return /^wf_[A-Za-z0-9_-]{20,}$/.test(key.trim());
}

// --- requests ---------------------------------------------------------------------------

export type Credential = "tenant" | "operator";

export class MissingCredentialError extends Error {
  readonly credential: Credential;

  constructor(credential: Credential) {
    super(credential === "tenant" ? "Enter a tenant API key to see its workflows." : "Sign in as an operator.");
    this.name = "MissingCredentialError";
    this.credential = credential;
  }
}

export async function wfFetch<T>(
  path: string,
  { method = "GET", body, as }: { method?: string; body?: unknown; as: Credential },
): Promise<T> {
  const token = as === "tenant" ? tenantKeyStore.get() : authStore.getToken();
  if (!token) {
    throw new MissingCredentialError(as);
  }
  const headers: Record<string, string> = { Authorization: `Bearer ${token}`, Accept: "application/json" };
  if (body !== undefined) {
    headers["Content-Type"] = "application/json";
  }
  const response = await fetch(`${WORKFLOW_BASE}${path}`, {
    method,
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const text = await response.text();
  let parsed: unknown = undefined;
  if (text) {
    try {
      parsed = JSON.parse(text);
    } catch {
      parsed = undefined;
    }
  }
  if (!response.ok) {
    throw new ApiError(response.status, parsed, response.headers.get("X-Request-Id"));
  }
  return parsed as T;
}

/** Builds a query string from the defined values only. */
export function query(params: Record<string, string | number | undefined | null>): string {
  const q = new URLSearchParams();
  for (const [k, v] of Object.entries(params)) {
    if (v !== undefined && v !== null && v !== "") {
      q.set(k, String(v));
    }
  }
  const s = q.toString();
  return s ? `?${s}` : "";
}

// --- presentation helpers ---------------------------------------------------------------

export const FINAL_STATUSES: readonly InstanceStatus[] = ["COMPLETED", "FAILED", "CANCELLED"];

export function isFinal(status: InstanceStatus): boolean {
  return FINAL_STATUSES.includes(status);
}

export type Tone = "success" | "warning" | "danger" | "accent" | "neutral";

export function statusTone(status: string): Tone {
  switch (status) {
    case "COMPLETED":
    case "APPROVED":
      return "success";
    case "WAITING":
    case "PENDING":
      return "warning";
    case "FAILED":
    case "REJECTED":
      return "danger";
    case "RUNNING":
    case "COMPENSATING":
      return "accent";
    default:
      return "neutral";
  }
}

/** How a timeline line reads: what kind of thing happened. */
export function historyTone(kind: string): Tone {
  if (["COMPLETED", "STEP_COMPLETED", "APPROVAL_DECIDED", "UNDONE", "COMPENSATED"].includes(kind)) return "success";
  if (["FAILED", "COMPENSATION_FAILED"].includes(kind)) return "danger";
  if (["RETRY_SCHEDULED", "RECOVERED", "CANCEL_REQUESTED", "COMPENSATING", "CANCELLED"].includes(kind)) return "warning";
  if (["WAITING", "TIMER_SET"].includes(kind)) return "accent";
  return "neutral";
}

/** The ledger transaction behind an instance, if its event was about one. */
export function ledgerTransactionOf(instance: Pick<Instance, "eventType" | "aggregateId">): string | null {
  return instance.eventType.startsWith("journal.transaction.") ? instance.aggregateId : null;
}
