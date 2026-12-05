/**
 * Reading the gateway's rate-limit headers, and firing bursts at it to watch them change.
 * The gateway answers every limited route with:
 *   RateLimit-Limit / RateLimit-Remaining / RateLimit-Reset  (the tightest limit that applied)
 *   Gateway-RateLimit-Policy                                  (which policy judged the request)
 *   Retry-After                                               (on a 429)
 */

export interface Shot {
  /** 1-based, in the order the requests were sent. */
  seq: number;
  phase: "burst" | "probe";
  status: number;
  /** Milliseconds from the start of the run to the response. */
  at: number;
  latencyMs: number;
  policy: string | null;
  limit: number | null;
  remaining: number | null;
  resetSeconds: number | null;
  retryAfterSeconds: number | null;
  requestId: string | null;
}

export interface Summary {
  sent: number;
  allowed: number;
  limited: number;
  /** Anything else: 401, 5xx, network failures (status 0). */
  other: number;
  /** Sequence number of the first 429, if any. */
  firstLimitedAt: number | null;
  policy: string | null;
  limit: number | null;
  /** Largest Retry-After seen. */
  retryAfterSeconds: number | null;
  /** Remaining allowance on the last allowed response. */
  lastRemaining: number | null;
}

function intHeader(headers: Headers, name: string): number | null {
  const raw = headers.get(name);
  if (raw === null || raw.trim() === "") return null;
  const n = Number(raw);
  return Number.isFinite(n) ? n : null;
}

export function readShot(
  seq: number,
  phase: Shot["phase"],
  status: number,
  headers: Headers,
  at: number,
  latencyMs: number,
): Shot {
  return {
    seq,
    phase,
    status,
    at,
    latencyMs,
    policy: headers.get("Gateway-RateLimit-Policy"),
    limit: intHeader(headers, "RateLimit-Limit"),
    remaining: intHeader(headers, "RateLimit-Remaining"),
    resetSeconds: intHeader(headers, "RateLimit-Reset"),
    retryAfterSeconds: intHeader(headers, "Retry-After"),
    requestId: headers.get("X-Request-Id"),
  };
}

export function summarize(shots: readonly Shot[]): Summary {
  const bySeq = [...shots].sort((a, b) => a.seq - b.seq);
  let allowed = 0;
  let limited = 0;
  let firstLimitedAt: number | null = null;
  let retryAfter: number | null = null;
  let policy: string | null = null;
  let limit: number | null = null;
  let lastRemaining: number | null = null;
  let lastAllowedAt = -1;
  for (const s of bySeq) {
    if (s.status === 429) {
      limited++;
      firstLimitedAt ??= s.seq;
      if (s.retryAfterSeconds !== null) retryAfter = Math.max(retryAfter ?? 0, s.retryAfterSeconds);
    } else if (s.status >= 200 && s.status < 400) {
      allowed++;
      // Concurrent responses arrive out of order: "last" means the latest to come back.
      if (s.remaining !== null && s.at >= lastAllowedAt) {
        lastRemaining = s.remaining;
        lastAllowedAt = s.at;
      }
    }
    policy ??= s.policy;
    limit ??= s.limit;
  }
  return {
    sent: shots.length,
    allowed,
    limited,
    other: shots.length - allowed - limited,
    firstLimitedAt,
    policy,
    limit,
    retryAfterSeconds: retryAfter,
    lastRemaining,
  };
}

export interface RunOptions {
  /** Requests in the burst. */
  count: number;
  /** All at once (in parallel) rather than one after another. */
  parallel: boolean;
  /** Single requests after the burst, `probeEveryMs` apart, to watch the allowance refill. */
  probes: number;
  probeEveryMs: number;
  url: string;
  token: string | null;
  signal: AbortSignal;
  onShot: (shot: Shot) => void;
}

const sleep = (ms: number, signal: AbortSignal) =>
  new Promise<void>((resolve) => {
    const t = setTimeout(resolve, ms);
    signal.addEventListener("abort", () => {
      clearTimeout(t);
      resolve();
    }, { once: true });
  });

/** Fires the burst, then the probes, reporting each response as it lands. */
export async function runBurst(o: RunOptions): Promise<void> {
  const start = performance.now();
  let seq = 0;
  const fire = async (phase: Shot["phase"]) => {
    const n = ++seq;
    const sent = performance.now();
    try {
      const res = await fetch(o.url, {
        headers: o.token ? { Authorization: `Bearer ${o.token}` } : {},
        signal: o.signal,
        cache: "no-store",
      });
      await res.body?.cancel(); // only the headers matter
      const now = performance.now();
      o.onShot(readShot(n, phase, res.status, res.headers, now - start, now - sent));
    } catch (e) {
      if (o.signal.aborted) return;
      const now = performance.now();
      o.onShot(readShot(n, phase, 0, new Headers(), now - start, now - sent));
      void e;
    }
  };

  if (o.parallel) {
    await Promise.all(Array.from({ length: o.count }, () => fire("burst")));
  } else {
    for (let i = 0; i < o.count && !o.signal.aborted; i++) await fire("burst");
  }
  for (let i = 0; i < o.probes && !o.signal.aborted; i++) {
    await sleep(o.probeEveryMs, o.signal);
    if (!o.signal.aborted) await fire("probe");
  }
}
