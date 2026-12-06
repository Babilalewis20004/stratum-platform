import { type FormEvent, useState } from "react";
import { Link, useParams } from "react-router";
import {
  type Dispute,
  type LabellerQuality,
  type Payout,
  type Project,
  type Span,
  alphaVerdict,
  fixed,
  percent,
  previewImport,
} from "../api/labelling";
import {
  downloadResults,
  useAgreement,
  useDawidSkene,
  useDisputes,
  useImportItems,
  useLabellerQuality,
  useLbProject,
  useLbStats,
  usePayouts,
  useResolve,
  useRetryPayout,
  useRunPayouts,
} from "../api/labellingQueries";
import { useAuth } from "../auth/useAuth";
import { Badge, Card, DateTime, Empty, ErrorNotice, Loading, Money, Notice, PageHeader, ShortId } from "../components/ui";
import { PayoutBadge } from "./LabellingWorkPage";

export function LabellingProjectPage() {
  const { id = "" } = useParams();
  const { hasRole } = useAuth();
  const project = useLbProject(id);

  if (!hasRole("OPERATOR")) {
    return <Notice tone="warning">This page is for operators.</Notice>;
  }
  if (project.isPending) return <Loading />;
  if (project.isError) return <ErrorNotice error={project.error} />;
  const p = project.data;
  return (
    <div className="stack">
      <PageHeader
        title={p.name}
        description={
          <>
            <Link to="/labelling">Projects</Link> · {p.kind === "SPANS" ? "Spans" : "Classification"} · {p.labels.join(", ")} · overlap {p.overlap}
            {p.maxOverlap > p.overlap && ` up to ${p.maxOverlap} below ${percent(p.minAgreement)} agreement`} · gold every {p.goldEvery}
          </>
        }
        actions={<DownloadResults project={p} />}
      />
      <StatTiles id={p.id} />
      <ImportItems id={p.id} />
      <AgreementCard project={p} />
      <LabellerQualityCard project={p} />
      {p.kind === "CLASSIFICATION" && <DawidSkeneCard id={p.id} />}
      <Disputes project={p} />
      <Payouts project={p} />
    </div>
  );
}

function Tile({ label, value, hint }: { label: string; value: number | string; hint?: string }) {
  return (
    <div className="card stat-tile" title={hint}>
      <div className="stat-label">{label}</div>
      <div className="stat-value num">{value}</div>
    </div>
  );
}

function StatTiles({ id }: { id: string }) {
  const stats = useLbStats(id);
  if (stats.isPending) return <Loading />;
  if (stats.isError) return <ErrorNotice error={stats.error} />;
  const s = stats.data;
  return (
    <>
      <div className="stat-tiles">
        <Tile label="Items" value={s.items} hint="Not counting gold questions" />
        <Tile label="Open" value={s.open} />
        <Tile label="Complete" value={s.complete} />
        <Tile label="Disputed" value={s.disputed} hint={`${s.resolved} resolved`} />
      </div>
      <div className="stat-tiles">
        <Tile label="Annotations" value={s.annotations} />
        <Tile label="Gold answers" value={s.goldAnswers} hint={`${s.goldItems} gold questions`} />
        <Tile label="Leased now" value={s.activeLeases} />
        <Tile label="Labellers" value={s.labellers} />
      </div>
    </>
  );
}

function ImportItems({ id }: { id: string }) {
  const importItems = useImportItems(id);
  const [text, setText] = useState("");
  const preview = text.trim() ? previewImport(text) : null;

  function onSubmit(e: FormEvent) {
    e.preventDefault();
    importItems.mutate(text, { onSuccess: () => setText("") });
  }

  return (
    <Card
      title="Import items"
      description={
        <>
          JSON Lines, one item per line: <code>{'{"externalId": "42", "text": "…"}'}</code>. Add <code>"gold"</code> with the right answer to make it a
          gold question. Importing the same externalId again is ignored.
        </>
      }
    >
      <form className="stack" onSubmit={onSubmit}>
        <textarea className="mono" rows={6} value={text} onChange={(e) => setText(e.target.value)} spellCheck={false} aria-label="Items as JSON Lines" />
        <label className="field">
          <span>…or a file</span>
          <input type="file" accept=".jsonl,.ndjson,.txt,application/x-ndjson" onChange={(e) => void e.target.files?.[0]?.text().then(setText)} />
        </label>
        {preview && (
          <small className="muted">
            {preview.lines} line{preview.lines === 1 ? "" : "s"}, {preview.gold} gold
            {preview.errors.length > 0 && <span className="negative"> · {preview.errors.slice(0, 3).join("; ")}</span>}
          </small>
        )}
        {importItems.isError && <ErrorNotice error={importItems.error} />}
        {importItems.isSuccess && (
          <Notice>
            Imported {importItems.data.imported} item(s), {importItems.data.gold} of them gold; {importItems.data.alreadyPresent} were already there.
          </Notice>
        )}
        <div className="row">
          <button type="submit" disabled={!preview || preview.errors.length > 0 || importItems.isPending}>
            {importItems.isPending ? "Importing…" : "Import"}
          </button>
        </div>
      </form>
    </Card>
  );
}

function AgreementCard({ project }: { project: Project }) {
  const numeric = project.kind === "CLASSIFICATION" && project.labels.every((l) => /^[0-9]{1,9}$/.test(l));
  const [metric, setMetric] = useState<"nominal" | "interval">("nominal");
  const agreement = useAgreement(project.id, metric);
  const verdict = alphaVerdict(agreement.data?.alpha ?? null);

  return (
    <Card
      title="Agreement"
      description={
        project.kind === "SPANS"
          ? "Krippendorff's alpha over characters: each character's label (or none), across the labellers who saw the item."
          : "Krippendorff's alpha: how much labellers agree beyond what chance would give. Gold questions are left out."
      }
      actions={
        numeric && (
          <div className="tabs">
            {(["nominal", "interval"] as const).map((m) => (
              <button key={m} className={m === metric ? "active" : ""} onClick={() => setMetric(m)}>
                {m === "nominal" ? "Nominal" : "Interval"}
              </button>
            ))}
          </div>
        )
      }
    >
      {agreement.isPending ? (
        <Loading />
      ) : agreement.isError ? (
        <ErrorNotice error={agreement.error} />
      ) : (
        <dl className="facts">
          <div>
            <dt>Alpha</dt>
            <dd className="balance">{fixed(agreement.data.alpha, 3)}</dd>
          </div>
          <div>
            <dt>Reading</dt>
            <dd>
              <Badge tone={verdict.tone}>{verdict.text}</Badge>
              <div className="faint">≥ 0.8 reliable; ≥ 0.667 tentative</div>
            </dd>
          </div>
          <div>
            <dt>Items</dt>
            <dd className="num">{agreement.data.items}</dd>
          </div>
          <div>
            <dt>Disagreement, observed / expected</dt>
            <dd className="num">
              {fixed(agreement.data.observedDisagreement, 3)} / {fixed(agreement.data.expectedDisagreement, 3)}
            </dd>
          </div>
        </dl>
      )}
    </Card>
  );
}

function held(q: LabellerQuality, project: Project): boolean {
  const min = project.pay?.minGoldAccuracy;
  return min != null && q.goldAccuracyHigh !== null && q.goldAccuracyHigh < min;
}

function LabellerQualityCard({ project }: { project: Project }) {
  const quality = useLabellerQuality(project.id);
  const min = project.pay?.minGoldAccuracy;
  return (
    <Card
      flush
      title="Labellers"
      description={
        <>
          Accuracy on gold questions with its 95% Wilson interval; agreement with the majority on items others labelled too.
          {min != null && ` Pay is held for anyone whose whole interval is below ${percent(min)}.`}
        </>
      }
    >
      {quality.isPending ? (
        <Loading />
      ) : quality.isError ? (
        <div className="card-body">
          <ErrorNotice error={quality.error} />
        </div>
      ) : quality.data.length === 0 ? (
        <Empty>No one has labelled anything yet.</Empty>
      ) : (
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>Labeller</th>
                <th className="right">Submitted</th>
                <th className="right">Gold answered</th>
                <th>Gold accuracy (95% interval)</th>
                <th className="right">With majority</th>
              </tr>
            </thead>
            <tbody>
              {quality.data.map((q) => (
                <tr key={q.labellerId}>
                  <td>
                    <strong>{q.name}</strong>
                  </td>
                  <td className="right num">{q.submitted}</td>
                  <td className="right num">{q.goldAnswered}</td>
                  <td>
                    {q.goldAccuracy === null ? (
                      <span className="faint">no gold yet</span>
                    ) : (
                      <span className="row">
                        <span className="num">{percent(q.goldAccuracy)}</span>
                        <span className="muted num">
                          ({percent(q.goldAccuracyLow)}–{percent(q.goldAccuracyHigh)})
                        </span>
                        {held(q, project) && <Badge tone="danger">pay held</Badge>}
                      </span>
                    )}
                  </td>
                  <td className="right num">
                    {percent(q.majorityAgreement)}
                    <span className="faint"> of {q.majorityItems}</span>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </Card>
  );
}

function DawidSkeneCard({ id }: { id: string }) {
  const ds = useDawidSkene(id, true);
  return (
    <Card
      flush
      title="Dawid-Skene"
      description="Each labeller's accuracy estimated from the labels alone, by expectation-maximisation, and each item's most likely label with labellers weighted by it."
    >
      {ds.isPending ? (
        <Loading label="Fitting…" />
      ) : ds.isError ? (
        <div className="card-body">
          <ErrorNotice error={ds.error} />
        </div>
      ) : (
        <>
          <div className="card-body">
            <dl className="facts">
              <div>
                <dt>Items</dt>
                <dd className="num">
                  {ds.data.items} <span className="faint">({ds.data.goldItems} gold, answers fixed)</span>
                </dd>
              </div>
              <div>
                <dt>Changed from majority</dt>
                <dd className="num">{ds.data.changedFromMajority}</dd>
              </div>
              <div>
                <dt>Ties broken</dt>
                <dd className="num">{ds.data.tiesBroken}</dd>
              </div>
              <div>
                <dt>Fit</dt>
                <dd>
                  {ds.data.iterations} iterations {ds.data.converged ? <Badge tone="success">converged</Badge> : <Badge tone="warning">stopped early</Badge>}
                </dd>
              </div>
            </dl>
          </div>
          {ds.data.labellers.length > 0 && (
            <div className="table-wrap">
              <table>
                <thead>
                  <tr>
                    <th>Labeller</th>
                    <th className="right">Annotations</th>
                    <th className="right">Estimated accuracy</th>
                    <th>Says, when the truth is…</th>
                  </tr>
                </thead>
                <tbody>
                  {ds.data.labellers.map((l) => (
                    <tr key={l.labellerId}>
                      <td>
                        <strong>{l.name}</strong>
                      </td>
                      <td className="right num">{l.annotations}</td>
                      <td className="right num">{percent(l.estimatedAccuracy)}</td>
                      <td>
                        <details>
                          <summary className="muted">confusion</summary>
                          <Confusion matrix={l.confusion} />
                        </details>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </>
      )}
    </Card>
  );
}

function Confusion({ matrix }: { matrix: Record<string, Record<string, number>> }) {
  const truths = Object.keys(matrix);
  const said = truths.length ? Object.keys(matrix[truths[0]!]!) : [];
  return (
    <table className="confusion">
      <thead>
        <tr>
          <th>truth ↓ / says →</th>
          {said.map((s) => (
            <th key={s} className="right">
              {s}
            </th>
          ))}
        </tr>
      </thead>
      <tbody>
        {truths.map((t) => (
          <tr key={t}>
            <th>{t}</th>
            {said.map((s) => (
              <td key={s} className={`right num ${s === t ? "diagonal" : ""}`}>
                {fixed(matrix[t]![s], 2)}
              </td>
            ))}
          </tr>
        ))}
      </tbody>
    </table>
  );
}

function Disputes({ project }: { project: Project }) {
  const disputes = useDisputes(project.id);
  const open = disputes.data?.filter((d) => d.resolution === null).length ?? 0;
  return (
    <Card
      flush
      title={
        <>
          Disputes {open > 0 && <Badge tone="warning">{open} open</Badge>}
        </>
      }
      description="Items whose labellers didn't agree enough even at the maximum overlap. The workflow engine opens a review for each; the answer given here is final."
    >
      {disputes.isPending ? (
        <Loading />
      ) : disputes.isError ? (
        <div className="card-body">
          <ErrorNotice error={disputes.error} />
        </div>
      ) : disputes.data.length === 0 ? (
        <Empty>No disputes.</Empty>
      ) : (
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>Item</th>
                <th>Votes</th>
                <th>Answer</th>
              </tr>
            </thead>
            <tbody>
              {disputes.data.map((d) => (
                <DisputeRow key={d.itemId} project={project} dispute={d} />
              ))}
            </tbody>
          </table>
        </div>
      )}
    </Card>
  );
}

type SpanVote = Span & { votes: number };

function DisputeRow({ project, dispute: d }: { project: Project; dispute: Dispute }) {
  const resolve = useResolve(project.id);
  const [chosen, setChosen] = useState<SpanVote[]>([]);
  const spanVotes = Array.isArray(d.votes) ? (d.votes as SpanVote[]) : [];
  const labelVotes = Array.isArray(d.votes) ? {} : d.votes;

  return (
    <tr>
      <td style={{ maxWidth: 380 }}>
        <strong className="mono">{d.externalId}</strong>
        <div className="wrap-anywhere">{d.text}</div>
        <div className="faint">{percent(d.agreement)} agreement</div>
      </td>
      <td>
        {project.kind === "CLASSIFICATION" ? (
          Object.entries(labelVotes)
            .sort((a, b) => b[1] - a[1])
            .map(([label, n]) => (
              <div key={label}>
                {label} <span className="num muted">× {n}</span>
              </div>
            ))
        ) : spanVotes.length === 0 ? (
          <span className="faint">no spans marked</span>
        ) : (
          spanVotes.map((s) => (
            <label key={`${s.start}-${s.end}-${s.label}`} className="checkbox">
              {d.resolution === null && (
                <input
                  type="checkbox"
                  checked={chosen.includes(s)}
                  onChange={(e) => setChosen(e.target.checked ? [...chosen, s] : chosen.filter((c) => c !== s))}
                />
              )}
              <span>
                “{d.text.slice(s.start, s.end)}” {s.label} <span className="num muted">× {s.votes}</span>
              </span>
            </label>
          ))
        )}
      </td>
      <td>
        {d.resolution !== null ? (
          <>
            <Badge tone="success">
              {"label" in d.resolution ? d.resolution.label : `${d.resolution.spans.length} span(s)`}
            </Badge>
            <div className="faint">
              by {d.resolvedBy}
              {d.resolvedAt && (
                <>
                  , <DateTime value={d.resolvedAt} />
                </>
              )}
            </div>
          </>
        ) : project.kind === "CLASSIFICATION" ? (
          <div className="row">
            {project.labels.map((l) => (
              <button key={l} className="small secondary" disabled={resolve.isPending} onClick={() => resolve.mutate({ itemId: d.itemId, answer: { label: l } })}>
                {l}
              </button>
            ))}
          </div>
        ) : (
          <button
            className="small"
            disabled={resolve.isPending}
            onClick={() =>
              resolve.mutate({ itemId: d.itemId, answer: { spans: chosen.map(({ start, end, label }) => ({ start, end, label })) } })
            }
          >
            {chosen.length === 0 ? "Resolve: nothing to mark" : `Resolve with ${chosen.length} span(s)`}
          </button>
        )}
        {resolve.isError && <ErrorNotice error={resolve.error} />}
      </td>
    </tr>
  );
}

function Payouts({ project }: { project: Project }) {
  const payouts = usePayouts(project.id);
  const run = useRunPayouts(project.id);
  const retry = useRetryPayout(project.id);

  if (!project.pay) {
    return (
      <Card title="Payouts">
        <Empty>This project doesn't pay labellers.</Empty>
      </Card>
    );
  }
  const pay = project.pay;
  return (
    <Card
      flush
      title="Payouts"
      description={
        <>
          <Money minor={pay.perAnnotation} currency={pay.currency} /> per annotation from account <ShortId id={pay.fundingAccountId} />. A run pays each
          labeller's unpaid annotations as one ledger transfer; the payout's id is the transfer's idempotency key, so sending it again can never pay twice.
        </>
      }
      actions={
        <button
          className="small"
          disabled={run.isPending}
          onClick={() => {
            if (window.confirm("Pay everyone's unpaid annotations in this project now?")) run.mutate();
          }}
        >
          {run.isPending ? "Paying…" : "Run payouts"}
        </button>
      }
    >
      {(run.isError || retry.isError) && (
        <div className="card-body">
          <ErrorNotice error={run.error ?? retry.error} />
        </div>
      )}
      {run.isSuccess && (
        <div className="card-body stack">
          <Notice>
            {run.data.payouts.length === 0 ? "Nothing new to pay." : `${run.data.payouts.length} payout(s) sent.`}
          </Notice>
          {run.data.skipped.length > 0 && (
            <Notice tone="warning">
              Not paid this time:
              {run.data.skipped.map((s) => (
                <span key={s.labellerId}>
                  {" "}
                  <strong>{s.name}</strong> ({s.annotations} annotations): {s.reason}.
                </span>
              ))}
            </Notice>
          )}
        </div>
      )}
      {payouts.isPending ? (
        <Loading />
      ) : payouts.isError ? (
        <div className="card-body">
          <ErrorNotice error={payouts.error} />
        </div>
      ) : payouts.data.length === 0 ? (
        <Empty>No payouts yet.</Empty>
      ) : (
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>Labeller</th>
                <th className="right">Annotations</th>
                <th className="right">Amount</th>
                <th>Status</th>
                <th>Ledger</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {payouts.data.map((p) => (
                <PayoutRow key={p.id} payout={p} busy={retry.isPending} onRetry={() => retry.mutate(p.id)} />
              ))}
            </tbody>
          </table>
        </div>
      )}
    </Card>
  );
}

function PayoutRow({ payout: p, busy, onRetry }: { payout: Payout; busy: boolean; onRetry: () => void }) {
  return (
    <tr>
      <td>
        <strong>{p.labellerName}</strong>
        <div className="faint">
          <DateTime value={p.createdAt} /> by {p.createdBy}
        </div>
      </td>
      <td className="right num">{p.annotations}</td>
      <td className="right">
        <Money minor={p.amount} currency={p.currency} />
      </td>
      <td>
        <PayoutBadge status={p.status} />
        {p.attempts > 1 && <span className="faint"> · {p.attempts} attempts</span>}
        {p.failure && <div className="faint wrap-anywhere">{p.failure}</div>}
      </td>
      <td>{p.ledgerTransactionId ? <Link to={`/transactions/${p.ledgerTransactionId}`}><ShortId id={p.ledgerTransactionId} /></Link> : <span className="faint">—</span>}</td>
      <td className="right">
        {p.status === "FAILED" && (
          <button className="small secondary" disabled={busy} onClick={onRetry}>
            Retry
          </button>
        )}
      </td>
    </tr>
  );
}

function DownloadResults({ project }: { project: Project }) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>(null);
  async function download() {
    setBusy(true);
    setError(null);
    try {
      const text = await downloadResults(project.id);
      const url = URL.createObjectURL(new Blob([text], { type: "application/x-ndjson" }));
      const a = document.createElement("a");
      a.href = url;
      a.download = `${project.name.replace(/[^A-Za-z0-9._-]+/g, "-")}-results.jsonl`;
      a.click();
      URL.revokeObjectURL(url);
    } catch (e) {
      setError(e);
    } finally {
      setBusy(false);
    }
  }
  return (
    <div className="stack">
      <button className="secondary" onClick={() => void download()} disabled={busy}>
        {busy ? "Preparing…" : "Download results"}
      </button>
      {error !== null && <ErrorNotice error={error} />}
    </div>
  );
}
