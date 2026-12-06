import { type FormEvent, type ReactNode, useCallback, useEffect, useRef, useState } from "react";
import { ApiError } from "../api/client";
import { type Project, type Span, type Task, labellerKeyStore, looksLikeLabellerKey } from "../api/labelling";
import { useLabellerKey, useMyPayouts, useMyProjects, useNextTask, useRelease, useSubmit } from "../api/labellingQueries";
import { Badge, Card, DateTime, Empty, ErrorNotice, Loading, Money, Notice, PageHeader } from "../components/ui";
import { addSpan, removeSpan, segments, trimSelection } from "../lib/spans";

/**
 * The labeller's view: pick a project, then take tasks one at a time. Each task is a lease; the
 * labeller answers it or skips it (and is never shown a skipped item again).
 */
export function LabellingWorkPage() {
  return (
    <div className="stack">
      <PageHeader
        title="Label"
        description="Work through a project's items one at a time, as a labeller. Some items are gold questions with a known answer: they are how your accuracy is measured, and look like any other item."
      />
      <LabellerGate>
        <Workbench />
      </LabellerGate>
    </div>
  );
}

function LabellerGate({ children }: { children: ReactNode }) {
  const key = useLabellerKey();
  const projects = useMyProjects();

  if (key === null) return <KeyForm />;
  if (projects.isPending) return <Loading label="Checking the labeller key…" />;
  if (projects.isError) {
    const rejected = projects.error instanceof ApiError && projects.error.status === 401;
    return (
      <div className="stack">
        {rejected ? (
          <ErrorNotice error={new Error("The labelling service didn't accept that key.")} title="Unknown labeller key" />
        ) : (
          <ErrorNotice error={projects.error} />
        )}
        <KeyForm />
      </div>
    );
  }
  return (
    <div className="stack">
      <div className="row tenant-bar">
        <span className="muted">Labelling with key</span>
        <code>{key.slice(0, 7)}…</code>
        <button className="secondary small" onClick={() => labellerKeyStore.set(null)}>
          Switch labeller
        </button>
      </div>
      {children}
    </div>
  );
}

function KeyForm() {
  const [value, setValue] = useState("");
  const valid = looksLikeLabellerKey(value);
  function onSubmit(e: FormEvent) {
    e.preventDefault();
    if (valid) labellerKeyStore.set(value);
  }
  return (
    <Card title="Labeller key" description="Paste your labeller key to start. It stays in this browser tab only.">
      <form className="row" onSubmit={onSubmit}>
        <label className="field grow">
          <span>Key</span>
          <input value={value} onChange={(e) => setValue(e.target.value)} placeholder="lb_…" autoComplete="off" spellCheck={false} className="mono" />
          <small>Operators register labellers, and see each key once, on the Labelling projects page.</small>
        </label>
        <button type="submit" disabled={!valid}>
          Use key
        </button>
      </form>
    </Card>
  );
}

function Workbench() {
  const projects = useMyProjects();
  const [projectId, setProjectId] = useState<string>("");
  const project = projects.data?.find((p) => p.id === projectId) ?? null;

  return (
    <>
      <Card title="Project">
        {projects.data && projects.data.length === 0 ? (
          <Empty>No projects yet.</Empty>
        ) : (
          <label className="field">
            <span>Work on</span>
            <select value={projectId} onChange={(e) => setProjectId(e.target.value)}>
              <option value="">Choose a project…</option>
              {projects.data?.map((p) => (
                <option key={p.id} value={p.id}>
                  {p.name} · {p.kind === "SPANS" ? "mark spans" : "classify"}
                </option>
              ))}
            </select>
          </label>
        )}
        {project?.instructions && (
          <div className="explain" style={{ marginTop: 12 }}>
            <p>{project.instructions}</p>
          </div>
        )}
      </Card>
      {project && <TaskRunner key={project.id} project={project} />}
      <MyPayouts />
    </>
  );
}

/** Leases a task, shows it, and moves on after each answer or skip. */
function TaskRunner({ project }: { project: Project }) {
  const next = useNextTask();
  const submit = useSubmit();
  const release = useRelease();
  const [task, setTask] = useState<Task | null | undefined>(undefined);
  const [done, setDone] = useState(0);
  const fetchNext = next.mutate;

  const load = useCallback(() => {
    fetchNext(project.id, { onSuccess: (t) => setTask(t) });
  }, [fetchNext, project.id]);

  useEffect(load, [load]);

  const busy = next.isPending || submit.isPending || release.isPending;
  const error = next.error ?? submit.error ?? release.error;
  // A lost lease can't be answered any more; the way on is a new task.
  const leaseLost = submit.error instanceof ApiError && submit.error.status === 409;

  function answer(a: { label: string } | { spans: Span[] }) {
    if (!task) return;
    submit.mutate(
      { task, answer: a },
      {
        onSuccess: () => {
          setDone((n) => n + 1);
          load();
        },
      },
    );
  }

  function skip() {
    if (!task) return;
    release.mutate(task, { onSuccess: load });
  }

  if (task === undefined) {
    return next.isError ? <ErrorNotice error={next.error} /> : <Loading label="Finding your next item…" />;
  }
  if (task === null) {
    return (
      <Card title="All done">
        <Empty>
          Nothing left for you in {project.name}
          {done > 0 ? `; you labelled ${done} item${done === 1 ? "" : "s"} this session` : ""}. Items you skipped won't come back.
        </Empty>
      </Card>
    );
  }
  return (
    <Card
      title={`Item ${task.externalId}`}
      description={
        <>
          Held for you until <DateTime value={task.leasedUntil} />; after that it may go to someone else.
          {done > 0 && ` ${done} done this session.`}
        </>
      }
      actions={
        <button className="secondary small" onClick={skip} disabled={busy}>
          Skip
        </button>
      }
    >
      <div className="stack">
        {error && (
          <>
            <ErrorNotice error={error} />
            {leaseLost && (
              <button className="secondary small" style={{ justifySelf: "start" }} onClick={load}>
                Get a new task
              </button>
            )}
          </>
        )}
        {project.kind === "CLASSIFICATION" ? (
          <Classify key={task.assignmentId} task={task} busy={busy} onAnswer={answer} />
        ) : (
          <MarkSpans key={task.assignmentId} task={task} busy={busy} onAnswer={answer} />
        )}
      </div>
    </Card>
  );
}

function Classify({ task, busy, onAnswer }: { task: Task; busy: boolean; onAnswer: (a: { label: string }) => void }) {
  const labels = task.project.labels;

  useEffect(() => {
    function onKey(e: KeyboardEvent) {
      if (busy || e.target instanceof HTMLInputElement || e.target instanceof HTMLTextAreaElement || e.target instanceof HTMLSelectElement) return;
      const n = Number(e.key);
      if (Number.isInteger(n) && n >= 1 && n <= Math.min(9, labels.length)) onAnswer({ label: labels[n - 1]! });
    }
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [busy, labels, onAnswer]);

  return (
    <>
      <blockquote className="item-text">{task.text}</blockquote>
      <div className="row">
        {labels.map((l, i) => (
          <button key={l} onClick={() => onAnswer({ label: l })} disabled={busy}>
            {i < 9 && <kbd>{i + 1}</kbd>} {l}
          </button>
        ))}
      </div>
    </>
  );
}

/** The selection's offsets in the text: each rendered piece carries its own start offset. */
function selectionOffsets(container: HTMLElement): { start: number; end: number } | null {
  const sel = window.getSelection();
  if (!sel || sel.rangeCount === 0 || sel.isCollapsed) return null;
  const range = sel.getRangeAt(0);
  const at = (node: Node, offset: number): number | null => {
    const piece = (node.nodeType === Node.TEXT_NODE ? node.parentElement : (node as Element))?.closest<HTMLElement>("[data-start]");
    if (!piece || !container.contains(piece)) return null;
    return Number(piece.dataset.start) + (node.nodeType === Node.TEXT_NODE ? offset : 0);
  };
  const start = at(range.startContainer, range.startOffset);
  const end = at(range.endContainer, range.endOffset);
  return start === null || end === null ? null : { start, end };
}

function MarkSpans({ task, busy, onAnswer }: { task: Task; busy: boolean; onAnswer: (a: { spans: Span[] }) => void }) {
  const labels = task.project.labels;
  const [label, setLabel] = useState(labels[0]!);
  const [spans, setSpans] = useState<Span[]>([]);
  const [problem, setProblem] = useState<string | null>(null);
  const textRef = useRef<HTMLDivElement>(null);

  function onMouseUp() {
    if (!textRef.current) return;
    const raw = selectionOffsets(textRef.current);
    if (!raw) return;
    window.getSelection()?.removeAllRanges();
    const picked = trimSelection(task.text, raw.start, raw.end);
    if (!picked) return;
    const result = addSpan(task.text, spans, { ...picked, label });
    if (result.ok) {
      setSpans(result.spans);
      setProblem(null);
    } else {
      setProblem(result.reason);
    }
  }

  return (
    <>
      <div className="row">
        <span className="muted">Label for the next selection:</span>
        <div className="tabs">
          {labels.map((l) => (
            <button key={l} className={l === label ? "active" : ""} onClick={() => setLabel(l)} type="button">
              {l}
            </button>
          ))}
        </div>
      </div>
      <div ref={textRef} className="item-text spans" onMouseUp={onMouseUp}>
        {segments(task.text, spans).map((s) =>
          s.span ? (
            <mark key={s.start} data-start={s.start} title={`${s.span.label}: click to remove`} onClick={() => setSpans(removeSpan(spans, s.span!))}>
              {task.text.slice(s.start, s.end)}
              <sup>{s.span.label}</sup>
            </mark>
          ) : (
            <span key={s.start} data-start={s.start}>
              {task.text.slice(s.start, s.end)}
            </span>
          ),
        )}
      </div>
      <small className="muted">Select text to mark it; click a mark to remove it. Submitting with no marks means there is nothing to label here.</small>
      {problem && <Notice tone="warning">{problem}</Notice>}
      <div className="row">
        <button onClick={() => onAnswer({ spans })} disabled={busy}>
          Submit {spans.length === 0 ? "(nothing to mark)" : `${spans.length} span${spans.length === 1 ? "" : "s"}`}
        </button>
        {spans.length > 0 && (
          <button className="secondary" onClick={() => setSpans([])} disabled={busy}>
            Clear
          </button>
        )}
      </div>
    </>
  );
}

function MyPayouts() {
  const payouts = useMyPayouts();
  return (
    <Card flush title="Your payouts" description="What you've been paid into your ledger account, per project run.">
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
                <th>When</th>
                <th className="right">Annotations</th>
                <th className="right">Amount</th>
                <th>Status</th>
              </tr>
            </thead>
            <tbody>
              {payouts.data.map((p) => (
                <tr key={p.id}>
                  <td className="muted">
                    <DateTime value={p.createdAt} />
                  </td>
                  <td className="right num">{p.annotations}</td>
                  <td className="right">
                    <Money minor={p.amount} currency={p.currency} />
                  </td>
                  <td>
                    <PayoutBadge status={p.status} />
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

export function PayoutBadge({ status }: { status: string }) {
  const tone = status === "PAID" ? "success" : status === "FAILED" ? "danger" : "warning";
  return <Badge tone={tone}>{status === "PENDING" ? "Sending" : status === "PAID" ? "Paid" : "Failed"}</Badge>;
}
