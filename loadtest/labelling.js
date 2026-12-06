// k6 load test for the labelling platform: many labellers working one project at once, then
// payouts for all of it through the real ledger.
//
// Setup creates a project (overlap 3, adaptive up to 5 below 70% agreement, a gold question
// every 10 items), imports ITEMS items plus GOLD gold questions, registers LABELLERS labellers
// and gives each a ledger account. Every VU is one labeller, looping: lease the next task, read
// it, take THINK_MS on average to "read" it (uniformly half to one and a half times that), answer
// it. Each item's text names its true label; a labeller answers it with their own accuracy (most
// 0.9, every fifth 0.6), so items do get extended and some disputed. When a labeller gets
// "nothing left" they wait a little and ask again until the test ends.
//
// What is measured: the latency of leasing a task ("next task", which locks the item it hands
// out and re-checks the slot count) and of submitting (which settles the item: complete, extend
// or dispute), with every labeller contending for the same oldest open items.
//
// The defaults (60 labellers, 2 s per item: about 30 tasks/s) are a busy project below the
// stack's capacity, and the thresholds apply to that. THINK_MS=0 turns it into a saturation test
// that finds the capacity (tasks/s) instead; its latencies are then queueing, and the latency
// thresholds are expected to fail.
//
// What is checked, after the load (teardown):
//   - every item was labelled by at least the overlap and at most the maximum, never twice by
//     the same labeller, and ends complete or disputed (the database's invariants, seen from
//     outside);
//   - once no item is open, the results file accounts for every annotation the stats count;
//   - a payout run pays every annotation once: the ledger balances add up to annotations x rate,
//     and a second run pays nothing.
//
// Run against the Docker Compose stack (see the README):
//   docker run --rm -i -e HOST=host.docker.internal grafana/k6 run - <loadtest/labelling.js
//   k6 run loadtest/labelling.js
//
// Talks to the labelling service (:8095) and the ledger (:8080) directly.

import http from "k6/http";
import { check, sleep } from "k6";
import exec from "k6/execution";
import { Counter } from "k6/metrics";
import encoding from "k6/encoding";

const HOST = __ENV.HOST || "localhost";
const LABELLING = __ENV.LABELLING_URL || `http://${HOST}:8095`;
const LEDGER = __ENV.LEDGER_URL || `http://${HOST}:8080`;
const ADMIN_TOKEN = __ENV.LABELLING_ADMIN_TOKEN || "dev-only-admin-token-change-me";
const LABELLERS = Number(__ENV.LABELLERS || 60);
const ITEMS = Number(__ENV.ITEMS || 2000);
const GOLD = Number(__ENV.GOLD || 50);
const DURATION = __ENV.DURATION || "90s";
const THINK_MS = Number(__ENV.THINK_MS ?? 2000);
const PAY = 25; // minor units per annotation
const LABELS = ["positive", "negative", "neutral"];

const accepted = new Counter("annotations_accepted");
const goldAccepted = new Counter("gold_accepted");
const failed = new Counter("failed_requests");
const idle = new Counter("nothing_left");

export const options = {
    scenarios: {
        labellers: { executor: "constant-vus", vus: LABELLERS, duration: DURATION },
    },
    thresholds: {
        "http_req_duration{name:next task}": ["p(95)<400"],
        "http_req_duration{name:submit}": ["p(95)<400"],
        failed_requests: ["count==0"],
    },
    summaryTrendStats: ["min", "med", "p(90)", "p(95)", "p(99)", "max", "count"],
    setupTimeout: "180s",
    teardownTimeout: "180s",
};

const JSON_HEADERS = { "Content-Type": "application/json" };
const ADMIN = { ...JSON_HEADERS, "X-Admin-Token": ADMIN_TOKEN };

function must(res, status, what) {
    if (res.status !== status) {
        throw new Error(`${what}: expected ${status}, got ${res.status}: ${res.body}`);
    }
    return res.body ? res.json() : null;
}

function ledgerToken() {
    const basic = encoding.b64encode("operator:operator");
    return must(http.post(`${LEDGER}/api/v1/auth/token`, null, { headers: { Authorization: `Basic ${basic}` } }),
        200, "ledger sign-in").accessToken;
}

function ledgerAccount(token, owner, type) {
    return must(http.post(`${LEDGER}/api/v1/accounts`, JSON.stringify({ ownerName: owner, accountType: type, currency: "GBP" }),
        { headers: { ...JSON_HEADERS, Authorization: `Bearer ${token}` } }), 201, `ledger account ${owner}`).id;
}

function balance(token, id) {
    return must(http.get(`${LEDGER}/api/v1/accounts/${id}`, { headers: { Authorization: `Bearer ${token}` } }), 200,
        `account ${id}`).balanceMinorUnits;
}

/** The true label of item i, written into its text so labellers can "read" it. */
function truth(i) {
    return LABELS[i % LABELS.length];
}

export function setup() {
    const run = Date.now().toString(36);
    const token = ledgerToken();
    // Dr labelling expense, Cr what is owed to each labeller: neither side can go negative.
    const funding = ledgerAccount(token, `labelling-${run}-expense`, "EXPENSE");

    const project = must(http.post(`${LABELLING}/admin/projects`, JSON.stringify({
        name: `loadtest-${run}`, kind: "CLASSIFICATION", labels: LABELS,
        overlap: 3, maxOverlap: 5, minAgreement: 0.7, goldEvery: 10,
        pay: { perAnnotation: PAY, currency: "GBP", fundingAccountId: funding },
    }), { headers: ADMIN }), 201, "project");

    const lines = [];
    for (let i = 0; i < ITEMS; i++) {
        lines.push(JSON.stringify({ externalId: `item-${i}`, text: `Item ${i}. The answer is ${truth(i)}.` }));
    }
    for (let g = 0; g < GOLD; g++) {
        lines.push(JSON.stringify({ externalId: `gold-${g}`, text: `Gold ${g}. The answer is ${truth(g)}.`, gold: { label: truth(g) } }));
    }
    const imported = must(http.post(`${LABELLING}/admin/projects/${project.id}/items`, lines.join("\n"),
        { headers: { "Content-Type": "application/x-ndjson", "X-Admin-Token": ADMIN_TOKEN } }), 200, "import");
    if (imported.imported !== ITEMS + GOLD) {
        throw new Error(`imported ${JSON.stringify(imported)}`);
    }

    const labellers = [];
    for (let i = 0; i < LABELLERS; i++) {
        const l = must(http.post(`${LABELLING}/admin/labellers`, JSON.stringify({ name: `lt-${run}-${i}` }), { headers: ADMIN }),
            201, `labeller ${i}`);
        const account = ledgerAccount(token, `labeller-${run}-${i}`, "LIABILITY");
        must(http.put(`${LABELLING}/admin/labellers/${l.id}/ledger-account`, JSON.stringify({ accountId: account }), { headers: ADMIN }),
            200, `ledger account for labeller ${i}`);
        labellers.push({ id: l.id, key: l.apiKey, account, accuracy: i % 5 === 4 ? 0.6 : 0.9 });
    }
    return { project: project.id, funding, labellers, token };
}

export default function (data) {
    const me = data.labellers[(exec.vu.idInTest - 1) % data.labellers.length];
    const auth = { Authorization: `Bearer ${me.key}` };
    const next = http.post(`${LABELLING}/api/v1/projects/${data.project}/tasks/next`, null,
        { headers: auth, tags: { name: "next task" } });
    if (next.status === 204) {
        idle.add(1);
        sleep(1);
        return;
    }
    if (!check(next, { "task leased": (r) => r.status === 200 })) {
        failed.add(1, { what: "next", status: String(next.status) });
        return;
    }
    const task = next.json();
    const right = task.text.match(/The answer is (\w+)\./)[1];
    const label = Math.random() < me.accuracy ? right : LABELS.filter((l) => l !== right)[Math.floor(Math.random() * 2)];
    if (THINK_MS > 0) {
        sleep((THINK_MS / 1000) * (0.5 + Math.random()));
    }
    const submit = http.post(`${LABELLING}/api/v1/tasks/${task.assignmentId}/annotation`,
        JSON.stringify({ leaseToken: task.leaseToken, annotation: { label } }),
        { headers: { ...JSON_HEADERS, ...auth }, tags: { name: "submit" } });
    if (!check(submit, { "annotation accepted": (r) => r.status === 201 })) {
        failed.add(1, { what: "submit", status: String(submit.status) });
        return;
    }
    (task.externalId.startsWith("gold-") ? goldAccepted : accepted).add(1);
}

export function teardown(data) {
    const stats = must(http.get(`${LABELLING}/admin/projects/${data.project}/stats`, { headers: ADMIN }), 200, "stats");
    console.log(`stats: ${JSON.stringify(stats)}`);

    // Every item, from the results file: overlap respected, nobody twice, settled.
    const results = http.get(`${LABELLING}/admin/projects/${data.project}/results`, { headers: ADMIN });
    must({ status: results.status, body: "" }, 200, "results");
    const problems = [];
    let annotations = 0;
    let complete = 0;
    let disputed = 0;
    let open = 0;
    let extended = 0;
    for (const line of results.body.split("\n")) {
        if (!line) continue;
        const item = JSON.parse(line);
        const n = item.annotations.length;
        annotations += n;
        const who = new Set(item.annotations.map((a) => a.labellerId));
        if (who.size !== n) problems.push(`${item.externalId}: a labeller annotated it twice`);
        if (n > 5) problems.push(`${item.externalId}: ${n} annotations, more than the maximum of 5`);
        if (n > 3) extended++;
        if (item.status === "COMPLETE") complete++;
        else if (item.status === "DISPUTED") disputed++;
        else open++;
        if (item.status !== "OPEN" && n < 3) problems.push(`${item.externalId}: ${item.status} with only ${n} annotations`);
    }
    console.log(`items: ${complete} complete, ${disputed} disputed (${stats.open} still open); ${extended} needed more than 3 labellers`);
    if (open > 0) problems.push(`${open} open items in the results file, which lists finished items only`);
    // The results file lists finished items only, so it accounts for every annotation once none is open.
    if (stats.open === 0 && annotations !== stats.annotations) {
        problems.push(`results show ${annotations} annotations, stats ${stats.annotations}`);
    }
    if (problems.length > 0) {
        throw new Error(`invariants broken:\n${problems.slice(0, 20).join("\n")}`);
    }

    // Pay for all of it, through the ledger, then check the money.
    const run = must(http.post(`${LABELLING}/admin/projects/${data.project}/payouts`, null, { headers: ADMIN }), 200, "payout run");
    const paid = run.payouts.filter((p) => p.status === "PAID");
    const owed = (stats.annotations + stats.goldAnswers) * PAY;
    const total = paid.reduce((s, p) => s + p.amount, 0);
    let credited = 0;
    for (const l of data.labellers) {
        credited += Math.abs(balance(data.token, l.account));
    }
    const debited = Math.abs(balance(data.token, data.funding));
    console.log(`payouts: ${paid.length}/${run.payouts.length} paid, ${run.skipped.length} skipped; `
        + `${total} paid for ${stats.annotations + stats.goldAnswers} annotations (owed ${owed}); `
        + `ledger: funding ${debited}, labellers ${credited}`);
    check(null, {
        "every payout paid": () => paid.length === run.payouts.length && run.skipped.length === 0,
        "paid exactly what was owed": () => total === owed,
        "the ledger agrees": () => debited === owed && credited === owed,
    });
    const again = must(http.post(`${LABELLING}/admin/projects/${data.project}/payouts`, null, { headers: ADMIN }), 200, "second payout run");
    check(again, { "a second run pays nothing": (r) => r.payouts.length === 0 });
}
