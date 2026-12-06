import { type FormEvent, useState } from "react";
import { Link, useNavigate } from "react-router";
import { type CreatedLabeller, type Kind, type Labeller, type NewProject, labellerKeyStore, parseLabels } from "../api/labelling";
import { useCreateLabeller, useCreateLbProject, useLabellers, useLbProjects, useSetLedgerAccount } from "../api/labellingQueries";
import { useAuth } from "../auth/useAuth";
import { Badge, Card, DateTime, Empty, ErrorNotice, Loading, Money, Notice, PageHeader, ShortId } from "../components/ui";

/** Operator view of the labelling platform: projects, and the labellers who work on them. */
export function LabellingProjectsPage() {
  const { hasRole } = useAuth();
  if (!hasRole("OPERATOR")) {
    return (
      <div className="stack">
        <PageHeader title="Labelling projects" />
        <Notice tone="warning">
          This page is for operators. Labellers work on the <Link to="/labelling/work">Label</Link> page with their own key.
        </Notice>
      </div>
    );
  }
  return (
    <div className="stack">
      <PageHeader
        title="Labelling projects"
        description="Text to classify or mark up, labelled by several people each; agreement, labeller quality, disputes and pay per project."
      />
      <Projects />
      <CreateProject />
      <Labellers />
    </div>
  );
}

function Projects() {
  const projects = useLbProjects();
  return (
    <Card flush title="Projects">
      {projects.isPending ? (
        <Loading />
      ) : projects.isError ? (
        <div className="card-body">
          <ErrorNotice error={projects.error} />
        </div>
      ) : projects.data.length === 0 ? (
        <Empty>No projects yet. Create one below.</Empty>
      ) : (
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>Project</th>
                <th>Kind</th>
                <th>Labels</th>
                <th>Overlap</th>
                <th className="right">Pay per annotation</th>
                <th>Created</th>
              </tr>
            </thead>
            <tbody>
              {projects.data.map((p) => (
                <tr key={p.id}>
                  <td>
                    <Link to={`/labelling/projects/${p.id}`}>
                      <strong>{p.name}</strong>
                    </Link>
                  </td>
                  <td>{p.kind === "SPANS" ? "Spans" : "Classification"}</td>
                  <td className="wrap-anywhere">{p.labels.join(", ")}</td>
                  <td className="num">
                    {p.overlap}
                    {p.maxOverlap > p.overlap && <span className="muted"> → {p.maxOverlap}</span>}
                  </td>
                  <td className="right">
                    {p.pay ? <Money minor={p.pay.perAnnotation} currency={p.pay.currency} /> : <span className="faint">unpaid</span>}
                  </td>
                  <td className="muted">
                    <DateTime value={p.createdAt} />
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

const UUID_PATTERN = "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}";

function CreateProject() {
  const create = useCreateLbProject();
  const navigate = useNavigate();
  const [name, setName] = useState("");
  const [kind, setKind] = useState<Kind>("CLASSIFICATION");
  const [labels, setLabels] = useState("");
  const [overlap, setOverlap] = useState("3");
  const [maxOverlap, setMaxOverlap] = useState("");
  const [minAgreement, setMinAgreement] = useState("");
  const [goldEvery, setGoldEvery] = useState("10");
  const [instructions, setInstructions] = useState("");
  const [paid, setPaid] = useState(false);
  const [perAnnotation, setPerAnnotation] = useState("");
  const [currency, setCurrency] = useState("GBP");
  const [fundingAccountId, setFundingAccountId] = useState("");
  const [minGoldAccuracy, setMinGoldAccuracy] = useState("");

  const adaptive = maxOverlap !== "" && Number(maxOverlap) > Number(overlap);

  function onSubmit(e: FormEvent) {
    e.preventDefault();
    const body: NewProject = {
      name: name.trim(),
      kind,
      labels: parseLabels(labels),
      overlap: Number(overlap),
      goldEvery: Number(goldEvery),
      maxOverlap: maxOverlap ? Number(maxOverlap) : undefined,
      minAgreement: minAgreement ? Number(minAgreement) : undefined,
      instructions: instructions.trim() || undefined,
      pay: paid
        ? {
            perAnnotation: Number(perAnnotation),
            currency: currency.trim().toUpperCase(),
            fundingAccountId: fundingAccountId.trim(),
            minGoldAccuracy: minGoldAccuracy ? Number(minGoldAccuracy) : undefined,
          }
        : undefined,
    };
    create.mutate(body, { onSuccess: (p) => navigate(`/labelling/projects/${p.id}`) });
  }

  return (
    <Card title="New project" description="Every item is labelled by at least the overlap; gold questions are mixed in at the rate given.">
      <form className="stack" onSubmit={onSubmit}>
        <div className="form-grid">
          <label className="field">
            <span>Name</span>
            <input value={name} onChange={(e) => setName(e.target.value)} required maxLength={200} />
          </label>
          <label className="field">
            <span>Kind</span>
            <select value={kind} onChange={(e) => setKind(e.target.value as Kind)}>
              <option value="CLASSIFICATION">Classification: one label per item</option>
              <option value="SPANS">Spans: mark parts of the text</option>
            </select>
          </label>
          <label className="field full">
            <span>Labels</span>
            <input value={labels} onChange={(e) => setLabels(e.target.value)} required placeholder={kind === "SPANS" ? "PER, ORG, LOC" : "positive, negative, neutral"} />
            <small>Comma separated. For an interval scale (agreement weighted by distance), use whole numbers: 1, 2, 3, 4, 5.</small>
          </label>
          <label className="field">
            <span>Overlap</span>
            <input type="number" min={1} max={10} value={overlap} onChange={(e) => setOverlap(e.target.value)} required />
            <small>Labellers per item.</small>
          </label>
          <label className="field">
            <span>Gold every</span>
            <input type="number" min={2} max={100} value={goldEvery} onChange={(e) => setGoldEvery(e.target.value)} required />
            <small>One gold question per this many items a labeller does.</small>
          </label>
          <label className="field">
            <span>Up to (adaptive overlap)</span>
            <input type="number" min={1} max={10} value={maxOverlap} onChange={(e) => setMaxOverlap(e.target.value)} placeholder="same as overlap" />
            <small>Ask more labellers, one at a time, while they disagree.</small>
          </label>
          <label className="field">
            <span>Minimum agreement</span>
            <input
              type="number"
              min={0.501}
              max={1}
              step={0.001}
              value={minAgreement}
              onChange={(e) => setMinAgreement(e.target.value)}
              required={adaptive}
              placeholder={adaptive ? "e.g. 0.7" : "optional"}
            />
            <small>Share of labellers who must agree; below it at the maximum, the item is disputed.</small>
          </label>
          <label className="field full">
            <span>Instructions</span>
            <textarea value={instructions} onChange={(e) => setInstructions(e.target.value)} maxLength={10000} />
          </label>
          <label className="checkbox full">
            <input type="checkbox" checked={paid} onChange={(e) => setPaid(e.target.checked)} />
            Pay labellers per annotation, through the ledger
          </label>
          {paid && (
            <>
              <label className="field">
                <span>Per annotation (minor units)</span>
                <input type="number" min={1} max={1000000} value={perAnnotation} onChange={(e) => setPerAnnotation(e.target.value)} required />
                <small>
                  {perAnnotation && /^[A-Z]{3}$/i.test(currency) && (
                    <>
                      = <Money minor={Number(perAnnotation)} currency={currency.toUpperCase()} /> each
                    </>
                  )}
                </small>
              </label>
              <label className="field">
                <span>Currency</span>
                <input value={currency} onChange={(e) => setCurrency(e.target.value)} required pattern="[A-Za-z]{3}" maxLength={3} />
              </label>
              <label className="field">
                <span>Funding account</span>
                <input value={fundingAccountId} onChange={(e) => setFundingAccountId(e.target.value)} required pattern={UUID_PATTERN} className="mono" />
                <small>The ledger account payouts are drawn from.</small>
              </label>
              <label className="field">
                <span>Minimum gold accuracy</span>
                <input type="number" min={0.01} max={1} step={0.01} value={minGoldAccuracy} onChange={(e) => setMinGoldAccuracy(e.target.value)} placeholder="optional" />
                <small>Hold pay for labellers who are clearly below this on gold questions.</small>
              </label>
            </>
          )}
        </div>
        {create.isError && <ErrorNotice error={create.error} />}
        <div className="row">
          <button type="submit" disabled={create.isPending}>
            {create.isPending ? "Creating…" : "Create project"}
          </button>
        </div>
      </form>
    </Card>
  );
}

function Labellers() {
  const labellers = useLabellers();
  const [created, setCreated] = useState<CreatedLabeller | null>(null);
  return (
    <Card flush title="Labellers" description="Each labeller signs in with their own key. Payouts go to the ledger account set here.">
      <div className="card-body">
        <CreateLabeller onCreated={setCreated} />
        {created && <NewKey labeller={created} onDone={() => setCreated(null)} />}
      </div>
      {labellers.isPending ? (
        <Loading />
      ) : labellers.isError ? (
        <div className="card-body">
          <ErrorNotice error={labellers.error} />
        </div>
      ) : labellers.data.length === 0 ? (
        <Empty>No labellers yet.</Empty>
      ) : (
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>Labeller</th>
                <th>Ledger account</th>
                <th>Since</th>
              </tr>
            </thead>
            <tbody>
              {labellers.data.map((l) => (
                <tr key={l.id}>
                  <td>
                    <strong>{l.name}</strong>
                    <div className="faint">
                      <ShortId id={l.id} />
                    </div>
                  </td>
                  <td>
                    <LedgerAccountEditor labeller={l} />
                  </td>
                  <td className="muted">
                    <DateTime value={l.createdAt} />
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

function CreateLabeller({ onCreated }: { onCreated: (l: CreatedLabeller) => void }) {
  const create = useCreateLabeller();
  const [name, setName] = useState("");
  function onSubmit(e: FormEvent) {
    e.preventDefault();
    create.mutate(name.trim(), {
      onSuccess: (l) => {
        setName("");
        onCreated(l);
      },
    });
  }
  return (
    <form className="stack" onSubmit={onSubmit}>
      <div className="row">
        <label className="field grow">
          <span>New labeller</span>
          <input value={name} onChange={(e) => setName(e.target.value)} maxLength={100} pattern="[A-Za-z0-9][A-Za-z0-9 ._\-]*" required />
        </label>
        <button type="submit" disabled={create.isPending || !name.trim()}>
          {create.isPending ? "Creating…" : "Register labeller"}
        </button>
      </div>
      {create.isError && <ErrorNotice error={create.error} />}
    </form>
  );
}

function NewKey({ labeller, onDone }: { labeller: CreatedLabeller; onDone: () => void }) {
  const navigate = useNavigate();
  return (
    <div className="stack" style={{ marginTop: 14 }}>
      <Notice tone="warning">
        <strong>{labeller.name}</strong>'s key is shown once; only its hash is stored. Give it to them now.
      </Notice>
      <div className="key-box">
        <code>{labeller.apiKey}</code>
        <button className="secondary small" onClick={() => void navigator.clipboard?.writeText(labeller.apiKey)}>
          Copy
        </button>
        <button
          className="small"
          onClick={() => {
            labellerKeyStore.set(labeller.apiKey);
            onDone();
            navigate("/labelling/work");
          }}
        >
          Label as {labeller.name}
        </button>
      </div>
    </div>
  );
}

function LedgerAccountEditor({ labeller }: { labeller: Labeller }) {
  const save = useSetLedgerAccount();
  const [value, setValue] = useState<string | null>(null);
  const valid = value !== null && new RegExp(`^${UUID_PATTERN}$`).test(value.trim());

  if (value === null) {
    return (
      <span className="row">
        {labeller.ledgerAccountId ? <ShortId id={labeller.ledgerAccountId} /> : <Badge tone="warning">not set: can't be paid</Badge>}
        <button className="link" onClick={() => setValue(labeller.ledgerAccountId ?? "")}>
          {labeller.ledgerAccountId ? "change" : "set"}
        </button>
      </span>
    );
  }
  return (
    <form
      className="decision"
      onSubmit={(e) => {
        e.preventDefault();
        if (valid) save.mutate({ labellerId: labeller.id, accountId: value.trim() }, { onSuccess: () => setValue(null) });
      }}
    >
      <input
        aria-label={`Ledger account for ${labeller.name}`}
        className="mono"
        value={value}
        onChange={(e) => setValue(e.target.value)}
        placeholder="ledger account id"
        style={{ minWidth: 300 }}
      />
      <button className="small" type="submit" disabled={!valid || save.isPending}>
        Save
      </button>
      <button className="small secondary" type="button" onClick={() => setValue(null)}>
        Cancel
      </button>
      {save.isError && <ErrorNotice error={save.error} />}
    </form>
  );
}
