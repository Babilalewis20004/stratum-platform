/**
 * The labelling platform's API, through the portal's /lb/ proxy. Two kinds of credential, as for
 * the workflow engine:
 *  - labeller endpoints (/api/v1/...) take the labeller's own lb_ key, pasted into the portal and
 *    kept in sessionStorage, never localStorage;
 *  - operator endpoints (/admin/...) take the ledger session's token (OPERATOR role).
 * Types are written by hand: the service publishes no OpenAPI document.
 */
import { authStore } from "../auth/authStore";
import { ApiError } from "./client";

export const LABELLING_BASE = "/lb";

export type Kind = "CLASSIFICATION" | "SPANS";

export interface Pay {
  perAnnotation: number;
  currency: string;
  fundingAccountId: string;
  minGoldAccuracy: number | null;
}

export interface Project {
  id: string;
  name: string;
  kind: Kind;
  labels: string[];
  overlap: number;
  maxOverlap: number;
  minAgreement: number | null;
  goldEvery: number;
  instructions: string | null;
  createdAt: string;
  pay: Pay | null;
}

export interface NewProject {
  name: string;
  kind: Kind;
  labels: string[];
  overlap: number;
  maxOverlap?: number;
  minAgreement?: number;
  goldEvery?: number;
  instructions?: string;
  pay?: { perAnnotation: number; currency: string; fundingAccountId: string; minGoldAccuracy?: number };
}

export interface Stats {
  items: number;
  open: number;
  complete: number;
  disputed: number;
  resolved: number;
  annotations: number;
  goldItems: number;
  goldAnswers: number;
  activeLeases: number;
  labellers: number;
}

export interface ImportResult {
  imported: number;
  gold: number;
  alreadyPresent: number;
}

export interface Agreement {
  metric: string;
  unit: "item" | "character";
  alpha: number | null;
  items: number;
  pairableValues: number;
  observedDisagreement: number;
  expectedDisagreement: number;
}

export interface LabellerQuality {
  labellerId: string;
  name: string;
  submitted: number;
  goldAnswered: number;
  goldExact: number;
  goldAccuracy: number | null;
  goldAccuracyLow: number | null;
  goldAccuracyHigh: number | null;
  goldMeanScore: number | null;
  majorityItems: number;
  majorityAgreement: number | null;
}

export interface LabellerEstimate {
  labellerId: string;
  name: string;
  annotations: number;
  estimatedAccuracy: number;
  confusion: Record<string, Record<string, number>>;
}

export interface DawidSkeneReport {
  iterations: number;
  converged: boolean;
  logLikelihood: number;
  items: number;
  goldItems: number;
  priors: Record<string, number>;
  changedFromMajority: number;
  tiesBroken: number;
  labellers: LabellerEstimate[];
}

export interface Span {
  start: number;
  end: number;
  label: string;
}

export type Answer = { label: string } | { spans: Span[] };

export interface Dispute {
  itemId: string;
  externalId: string;
  text: string;
  votes: Record<string, number> | (Span & { votes: number })[];
  agreement: number;
  resolution: Answer | null;
  resolvedBy: string | null;
  resolvedAt: string | null;
}

export type PayoutStatus = "PENDING" | "PAID" | "FAILED";

export interface Payout {
  id: string;
  projectId: string;
  labellerId: string;
  labellerName: string;
  annotations: number;
  perAnnotation: number;
  amount: number;
  currency: string;
  status: PayoutStatus;
  attempts: number;
  ledgerTransactionId: string | null;
  failure: string | null;
  createdBy: string;
  createdAt: string;
  finishedAt: string | null;
}

export interface PayoutRun {
  payouts: Payout[];
  skipped: { labellerId: string; name: string; annotations: number; reason: string }[];
}

export interface Labeller {
  id: string;
  name: string;
  createdAt: string;
  ledgerAccountId: string | null;
}

export interface CreatedLabeller extends Labeller {
  apiKey: string;
}

export interface Task {
  assignmentId: string;
  leaseToken: string;
  leasedUntil: string;
  itemId: string;
  externalId: string;
  text: string;
  project: Project;
}

// --- the labeller's key -------------------------------------------------------------------

const KEY_STORAGE = "labelling.labellerKey";
const keyListeners = new Set<() => void>();

function readKey(): string | null {
  try {
    return typeof sessionStorage === "undefined" ? null : sessionStorage.getItem(KEY_STORAGE);
  } catch {
    return null;
  }
}

let labellerKey: string | null = readKey();

export const labellerKeyStore = {
  subscribe(listener: () => void) {
    keyListeners.add(listener);
    return () => keyListeners.delete(listener);
  },
  get(): string | null {
    return labellerKey;
  },
  set(key: string | null) {
    const trimmed = key?.trim() || null;
    labellerKey = trimmed;
    if (trimmed) {
      sessionStorage.setItem(KEY_STORAGE, trimmed);
    } else {
      sessionStorage.removeItem(KEY_STORAGE);
    }
    keyListeners.forEach((l) => l());
  },
};

/** Labeller keys look like lb_ followed by URL-safe base64. */
export function looksLikeLabellerKey(key: string): boolean {
  return /^lb_[A-Za-z0-9_-]{20,}$/.test(key.trim());
}

// --- requests -----------------------------------------------------------------------------

export type Credential = "labeller" | "operator";

export class MissingLabellingCredentialError extends Error {
  readonly credential: Credential;

  constructor(credential: Credential) {
    super(credential === "labeller" ? "Enter your labeller key to start." : "Sign in as an operator.");
    this.name = "MissingLabellingCredentialError";
    this.credential = credential;
  }
}

/**
 * Calls the labelling service. A string body is sent as JSON Lines (imports); anything else as
 * JSON. {@code text: true} returns the raw body (the JSON Lines results), otherwise parsed JSON,
 * or null for 204 (no task left).
 */
export async function lbFetch<T>(
  path: string,
  { method = "GET", body, as, text = false }: { method?: string; body?: unknown; as: Credential; text?: boolean },
): Promise<T> {
  const token = as === "labeller" ? labellerKeyStore.get() : authStore.getToken();
  if (!token) {
    throw new MissingLabellingCredentialError(as);
  }
  const headers: Record<string, string> = { Authorization: `Bearer ${token}`, Accept: "application/json" };
  if (typeof body === "string") {
    headers["Content-Type"] = "application/x-ndjson";
  } else if (body !== undefined) {
    headers["Content-Type"] = "application/json";
  }
  const response = await fetch(`${LABELLING_BASE}${path}`, {
    method,
    headers,
    body: body === undefined ? undefined : typeof body === "string" ? body : JSON.stringify(body),
  });
  const raw = await response.text();
  let parsed: unknown = undefined;
  if (raw && !(text && response.ok)) {
    try {
      parsed = JSON.parse(raw);
    } catch {
      parsed = undefined;
    }
  }
  if (!response.ok) {
    throw new ApiError(response.status, parsed, response.headers.get("X-Request-Id"));
  }
  if (text) {
    return raw as T;
  }
  return (response.status === 204 ? null : parsed) as T;
}

// --- presentation helpers -----------------------------------------------------------------

/** "0.74", or an em dash when there is nothing to show. */
export function fixed(n: number | null | undefined, digits = 2): string {
  return n === null || n === undefined || Number.isNaN(n) ? "—" : n.toFixed(digits);
}

/** "84%" for 0.84. */
export function percent(n: number | null | undefined): string {
  return n === null || n === undefined || Number.isNaN(n) ? "—" : `${Math.round(n * 100)}%`;
}

/**
 * How to read Krippendorff's alpha, by Krippendorff's own rule of thumb: rely on data at 0.8 or
 * above, draw tentative conclusions from 0.667, and not below.
 */
export function alphaVerdict(alpha: number | null): { tone: "success" | "warning" | "danger" | "neutral"; text: string } {
  if (alpha === null) return { tone: "neutral", text: "Not enough overlapping annotations yet" };
  if (alpha >= 0.8) return { tone: "success", text: "Reliable" };
  if (alpha >= 0.667) return { tone: "warning", text: "Tentative" };
  return { tone: "danger", text: "Unreliable" };
}

/** Splits "pos, neg,  neutral" into labels, dropping blanks and repeats. */
export function parseLabels(input: string): string[] {
  return [...new Set(input.split(",").map((l) => l.trim()).filter(Boolean))];
}

/** Checks pasted JSON Lines before sending: how many lines, and which can't be parsed. */
export function previewImport(input: string): { lines: number; gold: number; errors: string[] } {
  let lines = 0;
  let gold = 0;
  const errors: string[] = [];
  input.split(/\r?\n/).forEach((line, i) => {
    if (!line.trim()) return;
    lines++;
    try {
      const item = JSON.parse(line);
      if (typeof item !== "object" || item === null || Array.isArray(item)) {
        errors.push(`line ${i + 1}: not a JSON object`);
      } else if ("gold" in item) {
        gold++;
      }
    } catch {
      errors.push(`line ${i + 1}: not valid JSON`);
    }
  });
  return { lines, gold, errors };
}
