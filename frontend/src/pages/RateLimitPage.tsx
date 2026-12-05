import { useMemo, useRef, useState } from "react";
import { authStore } from "../auth/authStore";
import { Badge, Card, Notice, PageHeader } from "../components/ui";
import { type Shot, runBurst, summarize } from "../lib/rateLimit";

/** A cheap read on the `default` policy: one row, so the ledger does almost no work. */
const TARGET = "/api/v1/accounts?limit=1";

/**
 * Fires a burst of requests through the gateway and plots what its rate limiter answered:
 * the allowance draining request by request, the 429s once it is gone, and (with probes)
 * the token bucket refilling afterwards.
 */
export function RateLimitPage() {
  const [count, setCount] = useState(60);
  const [parallel, setParallel] = useState(false);
  const [probes, setProbes] = useState(true);
  const [shots, setShots] = useState<Shot[]>([]);
  const [running, setRunning] = useState(false);
  const abort = useRef<AbortController | null>(null);

  const summary = useMemo(() => summarize(shots), [shots]);

  async function start() {
    abort.current?.abort();
    const controller = new AbortController();
    abort.current = controller;
    setShots([]);
    setRunning(true);
    try {
      await runBurst({
        count,
        parallel,
        probes: probes ? 8 : 0,
        probeEveryMs: 1000,
        url: TARGET,
        token: authStore.getToken(),
        signal: controller.signal,
        onShot: (s) => setShots((prev) => [...prev, s]),
      });
    } finally {
      if (abort.current === controller) setRunning(false);
    }
  }

  function stop() {
    abort.current?.abort();
    setRunning(false);
  }

  return (
    <>
      <PageHeader
        title="Rate limits"
        description={
          <>
            Fire a burst of reads through the gateway and watch your allowance drain, the 429s arrive, and the bucket
            refill. Each request costs one token from every limit that applies to you; the gateway reports the tightest.
          </>
        }
      />
      <div className="stack">
        <Card title="Burst" description={<>Each request is <code>GET {TARGET}</code>, judged by the gateway before it reaches the ledger.</>}>
          <div className="row burst-controls">
              <label className="field">
                <span>Requests</span>
                <input
                  type="number"
                  min={1}
                  max={150}
                  value={count}
                  onChange={(e) => setCount(Math.min(150, Math.max(1, Number(e.target.value) || 1)))}
                />
              </label>
              <label className="checkbox">
                <input type="checkbox" checked={parallel} onChange={(e) => setParallel(e.target.checked)} />
                All at once (in parallel)
              </label>
              <label className="checkbox">
                <input type="checkbox" checked={probes} onChange={(e) => setProbes(e.target.checked)} />
                Then probe once a second for 8 s
              </label>
              <span className="spacer" />
              {running ? (
                <button className="secondary" onClick={stop}>
                  Stop
                </button>
              ) : (
                <button onClick={() => void start()}>Fire burst</button>
              )}
          </div>
        </Card>

        {shots.length > 0 && (
          <>
            <div className="stat-tiles">
              <Stat label="Allowed" value={summary.allowed} />
              <Stat label="Refused with 429" value={summary.limited} />
              <Stat
                label="First 429"
                value={summary.firstLimitedAt === null ? "—" : `#${summary.firstLimitedAt}`}
              />
              <Stat
                label="Retry-After"
                value={summary.retryAfterSeconds === null ? "—" : `${summary.retryAfterSeconds} s`}
              />
            </div>
            <Card
              title="Allowance per request"
              description={
                <>
                  Column height is <code>RateLimit-Remaining</code> on each response
                  {summary.limit !== null && (
                    <>
                      , out of <code>RateLimit-Limit</code> {summary.limit}
                    </>
                  )}
                  {summary.policy && (
                    <>
                      {" "}
                      · policy <Badge tone="accent">{summary.policy}</Badge>
                    </>
                  )}
                </>
              }
            >
              <div className="stack">
                <BurstChart shots={shots} limit={summary.limit} />
                {summary.other > 0 && (
                  <Notice tone="warning">
                    {summary.other} request{summary.other === 1 ? "" : "s"} failed for another reason (see the table).
                  </Notice>
                )}
                <details className="table-view">
                  <summary>Show as a table</summary>
                  <ShotTable shots={shots} />
                </details>
              </div>
            </Card>
          </>
        )}

        <Card title="How to read it">
          <div className="explain">
            <p>
              Your requests are limited per signed-in user (a token bucket: a burst allowance that refills at a steady
              rate) and per IP address. <strong>One after another</strong>, the allowance falls by one per request and
              then every request is refused until a token refills. <strong>All at once</strong>, the responses arrive
              out of order, but the Lua script in Redis runs each check atomically, so exactly as many succeed as there
              were tokens, plus any that refilled during the burst. (A browser sends at most six requests at a time to
              one server, so “all at once” is six in flight; the rest wait in the browser, which shows as latency.)
            </p>
            <p>
              A refused request never reaches the ledger. The probes after the burst show the bucket refilling: each
              one finds a few more tokens than the last one spent.
            </p>
          </div>
        </Card>
      </div>
    </>
  );
}

function Stat({ label, value }: { label: string; value: number | string }) {
  return (
    <div className="stat-tile card">
      <div className="stat-label">{label}</div>
      <div className="stat-value">{value}</div>
    </div>
  );
}

const W = 960;
const H = 260;
const PAD = { top: 12, right: 12, bottom: 28, left: 40 };

type Kind = "allowed" | "limited" | "other";
const kindOf = (s: Shot): Kind => (s.status === 429 ? "limited" : s.status >= 200 && s.status < 400 ? "allowed" : "other");
const KIND_LABEL: Record<Kind, string> = { allowed: "Allowed", limited: "Refused (429)", other: "Failed" };

/**
 * One column per request, in the order sent. Allowed requests rise to their remaining
 * allowance; refused and failed ones are short markers on the baseline, so nothing is hidden
 * at zero height.
 */
function BurstChart({ shots, limit }: { shots: Shot[]; limit: number | null }) {
  const [hover, setHover] = useState<Shot | null>(null);
  const sorted = useMemo(() => [...shots].sort((a, b) => a.seq - b.seq), [shots]);
  const n = Math.max(sorted.length, 1);
  const maxY = Math.max(limit ?? 0, ...sorted.map((s) => s.remaining ?? 0), 1);
  const plotW = W - PAD.left - PAD.right;
  const plotH = H - PAD.top - PAD.bottom;
  const band = plotW / n;
  const barW = Math.max(2, Math.min(24, band - 2));
  const y = (v: number) => PAD.top + plotH - (v / maxY) * plotH;
  const ticks = niceTicks(maxY);
  const firstProbe = sorted.find((s) => s.phase === "probe");
  const kinds = new Set(sorted.map(kindOf));

  return (
    <div className="burst-chart">
      <div className="legend" aria-hidden="true">
        {(["allowed", "limited", "other"] as const)
          .filter((k) => k !== "other" || kinds.has("other"))
          .map((k) => (
            <span key={k}>
              <i className={`key ${k}`} />
              {KIND_LABEL[k]}
            </span>
          ))}
      </div>
      <svg
        viewBox={`0 0 ${W} ${H}`}
        role="img"
        aria-label={`${sorted.length} requests: ${sorted.filter((s) => kindOf(s) === "allowed").length} allowed, ${sorted.filter((s) => kindOf(s) === "limited").length} refused`}
        onMouseLeave={() => setHover(null)}
      >
        {ticks.map((t) => (
          <g key={t}>
            <line className="grid" x1={PAD.left} x2={W - PAD.right} y1={y(t)} y2={y(t)} />
            <text className="tick" x={PAD.left - 8} y={y(t)} dy="0.32em" textAnchor="end">
              {t}
            </text>
          </g>
        ))}
        {firstProbe && (
          <g>
            <line
              className="divider"
              x1={PAD.left + (firstProbe.seq - 1) * band}
              x2={PAD.left + (firstProbe.seq - 1) * band}
              y1={PAD.top}
              y2={PAD.top + plotH}
            />
            <text className="tick" x={PAD.left + (firstProbe.seq - 1) * band - 6} y={PAD.top + 10} textAnchor="end">
              probes, 1 s apart →
            </text>
          </g>
        )}
        {sorted.map((s) => {
          const k = kindOf(s);
          const cx = PAD.left + (s.seq - 0.5) * band;
          const top = k === "allowed" ? y(Math.max(s.remaining ?? 0, 0)) : PAD.top + plotH - 6;
          const h = Math.max(PAD.top + plotH - top, 3);
          return (
            <g key={s.seq}>
              <path className={`bar ${k}`} d={columnPath(cx - barW / 2, PAD.top + plotH - h, barW, h)} />
              {/* Hit target: the whole band, not just the mark. */}
              <rect
                className="hit"
                x={cx - band / 2}
                y={PAD.top}
                width={band}
                height={plotH}
                onMouseEnter={() => setHover(s)}
              />
            </g>
          );
        })}
        <line className="axis" x1={PAD.left} x2={W - PAD.right} y1={PAD.top + plotH} y2={PAD.top + plotH} />
        <text className="tick" x={PAD.left} y={H - 8}>
          #1
        </text>
        <text className="tick" x={W - PAD.right} y={H - 8} textAnchor="end">
          #{sorted.length} · request, in the order sent
        </text>
      </svg>
      {hover && (
        <div
          className="chart-tip"
          // Clamped so the tip stays inside the card at either end.
          style={{ left: `${Math.min(90, Math.max(10, ((PAD.left + (hover.seq - 0.5) * band) / W) * 100))}%` }}
          role="status"
        >
          <strong>
            #{hover.seq} · {hover.status === 0 ? "network error" : `HTTP ${hover.status}`}
          </strong>
          <span>{KIND_LABEL[kindOf(hover)]}{hover.phase === "probe" ? " (probe)" : ""}</span>
          {hover.remaining !== null && <span>Remaining {hover.remaining}{hover.limit !== null ? ` of ${hover.limit}` : ""}</span>}
          {hover.retryAfterSeconds !== null && <span>Retry-After {hover.retryAfterSeconds} s</span>}
          <span>{Math.round(hover.latencyMs)} ms</span>
        </div>
      )}
    </div>
  );
}

/** A column with 4px rounded top corners and a square base. */
function columnPath(x: number, top: number, w: number, h: number): string {
  const r = Math.min(4, w / 2, h);
  const base = top + h;
  return `M${x},${base}V${top + r}Q${x},${top} ${x + r},${top}H${x + w - r}Q${x + w},${top} ${x + w},${top + r}V${base}Z`;
}

function niceTicks(max: number): number[] {
  const step = [1, 2, 5, 10, 20, 25, 50, 100].find((s) => max / s <= 5) ?? Math.ceil(max / 5);
  const out: number[] = [];
  for (let v = 0; v <= max; v += step) out.push(v);
  return out;
}

function ShotTable({ shots }: { shots: Shot[] }) {
  const sorted = [...shots].sort((a, b) => a.seq - b.seq);
  return (
    <div className="table-wrap">
      <table>
        <thead>
          <tr>
            <th>#</th>
            <th>Status</th>
            <th className="right">Remaining</th>
            <th className="right">Retry-After</th>
            <th className="right">Latency</th>
            <th>Request ID</th>
          </tr>
        </thead>
        <tbody>
          {sorted.map((s) => (
            <tr key={s.seq}>
              <td className="num">
                {s.seq}
                {s.phase === "probe" && <span className="faint"> probe</span>}
              </td>
              <td>
                <Badge tone={s.status === 429 ? "danger" : s.status >= 200 && s.status < 400 ? "success" : "warning"}>
                  {s.status === 0 ? "network error" : s.status}
                </Badge>
              </td>
              <td className="num right">{s.remaining ?? "—"}</td>
              <td className="num right">{s.retryAfterSeconds === null ? "—" : `${s.retryAfterSeconds} s`}</td>
              <td className="num right">{Math.round(s.latencyMs)} ms</td>
              <td>
                <code>{s.requestId ?? "—"}</code>
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}
