// k6 load test for the workflow engine: end-to-end latency, and fairness between tenants.
//
// Two tenants share the engine. Each has one workflow: on its own ledger transfers (matched by
// description), post a 1p fee back between the transfer's two accounts (a real ledger call, with
// an idempotency key) and finish. Transfers spread over ACCOUNTS accounts: the ledger locks the
// accounts a transfer touches, so one hot account would serialize every transfer and measure the
// ledger's lock queue instead of the engine.
//   noisy   NOISY_RATE transfers/s (default 40), far more than its quota of 10 concurrent instances
//   quiet   QUIET_RATE transfers/s (default 2)
// Every iteration posts a real transfer to the ledger. The quiet tenant's iterations then poll
// the workflow API for the instance their transaction started until it finishes: "e2e_quiet" is
// from posting the transfer to seeing it COMPLETED (ledger commit, outbox relay, Kafka, intake,
// waiting to be claimed, the fee call, plus up to POLL_MS of polling). The noisy tenant doesn't
// poll: hundreds of polling VUs would load the host more than the engine under test does.
//
// The fairness claim under test: the quiet tenant's latency doesn't follow the noisy tenant's
// backlog. Per-tenant quotas cap what the noisy tenant can run at once, and claiming deals
// round-robin across tenants with due work.
//
// At the end, teardown waits for both tenants' backlogs to drain, then reads the engine's own e2e
// histogram (from the ledger's commit, no polling) from the management port and prints its
// percentiles for both tenants: the noisy tenant's figure comes from there.
//
// Run against the Docker Compose stack (see the README):
//   docker run --rm -i -e HOST=host.docker.internal grafana/k6 run - <loadtest/workflow.js
//   k6 run loadtest/workflow.js
//
// Talks to the ledger directly (:8080), not through the gateway, whose rate limiter would be the
// thing measured instead.

import http from "k6/http";
import { check, sleep } from "k6";
import { Counter, Trend } from "k6/metrics";
import encoding from "k6/encoding";

const HOST = __ENV.HOST || "localhost";
const LEDGER = __ENV.LEDGER_URL || `http://${HOST}:8080`;
const WORKFLOW = __ENV.WORKFLOW_URL || `http://${HOST}:8090`;
const MANAGEMENT = __ENV.MANAGEMENT_URL || `http://${HOST}:8091`;
const ADMIN_TOKEN = __ENV.WORKFLOW_ADMIN_TOKEN || "dev-only-admin-token-change-me";
const NOISY_RATE = Number(__ENV.NOISY_RATE || 40);
const QUIET_RATE = Number(__ENV.QUIET_RATE || 2);
const DURATION = __ENV.DURATION || "60s";
const POLL_MS = Number(__ENV.POLL_MS || 100);
const GIVE_UP_S = Number(__ENV.GIVE_UP_S || 60);
/** The quiet tenant's p95 must stay under this: the fairness check. */
const QUIET_P95_MS = Number(__ENV.QUIET_P95_MS || 3000);
const ACCOUNTS = Number(__ENV.ACCOUNTS || 40);

const e2eQuiet = new Trend("e2e_quiet", true);
const unfinished = new Counter("unfinished");
const failed = new Counter("failed_requests");

export const options = {
    scenarios: {
        noisy: {
            executor: "constant-arrival-rate", exec: "noisy", rate: NOISY_RATE, timeUnit: "1s",
            duration: DURATION, preAllocatedVUs: 20, maxVUs: 200,
        },
        quiet: {
            executor: "constant-arrival-rate", exec: "quiet", rate: QUIET_RATE, timeUnit: "1s",
            duration: DURATION, preAllocatedVUs: 10, maxVUs: 200,
        },
    },
    thresholds: {
        e2e_quiet: [`p(95)<${QUIET_P95_MS}`],
        unfinished: ["count==0"],
        failed_requests: ["count==0"],
    },
    summaryTrendStats: ["min", "med", "p(90)", "p(95)", "p(99)", "max", "count"],
    setupTimeout: "120s",
    teardownTimeout: "300s",
};

const JSON_HEADERS = { "Content-Type": "application/json" };

function must(res, status, what) {
    if (res.status !== status) {
        throw new Error(`${what}: expected ${status}, got ${res.status}: ${res.body}`);
    }
    return res.json();
}

function ledgerToken() {
    const basic = encoding.b64encode("operator:operator");
    return must(http.post(`${LEDGER}/api/v1/auth/token`, null, { headers: { Authorization: `Basic ${basic}` } }),
        200, "ledger sign-in").accessToken;
}

function account(token, owner, type, allowNegative) {
    return must(http.post(`${LEDGER}/api/v1/accounts`, JSON.stringify({
        ownerName: owner, accountType: type, currency: "GBP", allowNegative,
    }), { headers: { ...JSON_HEADERS, Authorization: `Bearer ${token}` } }), 201, `account ${owner}`).id;
}

function tenant(name, marker) {
    const created = must(http.post(`${WORKFLOW}/admin/tenants`, JSON.stringify({ name }),
        { headers: { ...JSON_HEADERS, "X-Admin-Token": ADMIN_TOKEN } }), 201, `tenant ${name}`);
    const definition = {
        name: "fee",
        trigger: {
            event: "journal.transaction.posted",
            when: [{ path: "/description", op: "eq", value: marker }],
        },
        steps: [
            { id: "fee", type: "ledger.transfer", debit: { path: "/entries/1/accountId" },
              credit: { path: "/entries/0/accountId" }, amount: { value: 1 }, next: "done" },
            { id: "done", type: "end" },
        ],
    };
    must(http.post(`${WORKFLOW}/api/v1/definitions`, JSON.stringify(definition),
        { headers: { ...JSON_HEADERS, Authorization: `Bearer ${created.apiKey}` } }), 201, `definition for ${name}`);
    return { name, key: created.apiKey, marker };
}

export function setup() {
    const run = `${Date.now().toString(36)}`;
    const token = ledgerToken();
    const accounts = [];
    for (let i = 0; i < ACCOUNTS; i++) {
        accounts.push(account(token, `lt-${run}-${i}`, "ASSET", true));
    }
    return {
        run, token, accounts,
        noisy: tenant(`loadtest-${run}-noisy`, `lt-${run}-noisy`),
        quiet: tenant(`loadtest-${run}-quiet`, `lt-${run}-quiet`),
    };
}

function uuid() {
    // Good enough for idempotency keys in a load test.
    const h = "0123456789abcdef";
    let s = "";
    for (let i = 0; i < 32; i++) {
        s += h[Math.floor(Math.random() * 16)];
    }
    return `${s.slice(0, 8)}-${s.slice(8, 12)}-4${s.slice(13, 16)}-a${s.slice(17, 20)}-${s.slice(20)}`;
}

function transfer(data, t) {
    const a = Math.floor(Math.random() * data.accounts.length);
    const b = (a + 1 + Math.floor(Math.random() * (data.accounts.length - 1))) % data.accounts.length;
    const res = http.post(`${LEDGER}/api/v1/transfers`, JSON.stringify({
        debitAccountId: data.accounts[a], creditAccountId: data.accounts[b], amountMinorUnits: 100, currency: "GBP",
        referenceCode: `LT-${uuid().slice(0, 8)}`, description: t.marker,
    }), {
        headers: { ...JSON_HEADERS, Authorization: `Bearer ${data.token}`, "Idempotency-Key": uuid() },
        tags: { name: "ledger transfer" },
    });
    if (!check(res, { "transfer posted": (r) => r.status === 201 || r.status === 200 })) {
        failed.add(1, { tenant: t.name });
        return null;
    }
    return res.json().id;
}

export function noisy(data) {
    transfer(data, data.noisy);
}

export function quiet(data) {
    const t = data.quiet;
    const started = Date.now();
    const tx = transfer(data, t);
    if (tx === null) {
        return;
    }
    const deadline = started + GIVE_UP_S * 1000;
    while (Date.now() < deadline) {
        sleep(POLL_MS / 1000);
        const r = http.get(`${WORKFLOW}/api/v1/instances?aggregateId=${tx}`,
            { headers: { Authorization: `Bearer ${t.key}` }, tags: { name: "find instance" } });
        if (r.status !== 200) {
            failed.add(1, { tenant: t.name });
            return;
        }
        const items = r.json().items;
        if (items.length > 0 && ["COMPLETED", "FAILED", "CANCELLED"].includes(items[0].status)) {
            check(items[0], { "instance completed": (i) => i.status === "COMPLETED" });
            e2eQuiet.add(Date.now() - started);
            return;
        }
    }
    unfinished.add(1);
}

function backlog(body, name) {
    let n = 0;
    for (const line of body.split("\n")) {
        if (line.startsWith("workflow_instances_current{") && line.includes(`tenant="${name}"`)
            && (line.includes('state="due"') || line.includes('state="running"'))) {
            n += Number(line.split(" ").pop());
        }
    }
    return n;
}

/** Percentile from cumulative Prometheus buckets, interpolating linearly inside a bucket. */
function quantile(buckets, q) {
    const total = buckets[buckets.length - 1].count;
    if (total === 0) {
        return NaN;
    }
    const rank = q * total;
    let prevLe = 0;
    let prevCount = 0;
    for (const b of buckets) {
        if (b.count >= rank) {
            if (!isFinite(b.le)) {
                return prevLe;
            }
            const inBucket = b.count - prevCount;
            return inBucket === 0 ? b.le : prevLe + (b.le - prevLe) * ((rank - prevCount) / inBucket);
        }
        prevLe = b.le;
        prevCount = b.count;
    }
    return prevLe;
}

function scrape() {
    const res = http.get(`${MANAGEMENT}/actuator/prometheus`);
    if (res.status !== 200) {
        throw new Error(`could not read ${MANAGEMENT}/actuator/prometheus: ${res.status}`);
    }
    return res.body;
}

export function teardown(data) {
    // The backlog gauge refreshes every 5 s: wait for two zero readings in a row.
    const drainStarted = Date.now();
    let zeros = 0;
    while (zeros < 2 && Date.now() - drainStarted < 240000) {
        const body = scrape();
        zeros = backlog(body, data.noisy.name) + backlog(body, data.quiet.name) === 0 ? zeros + 1 : 0;
        sleep(5);
    }
    console.log(`backlog drained ${Math.round((Date.now() - drainStarted) / 1000)} s after the load stopped`);
    const res = { body: scrape() };
    for (const who of ["noisy", "quiet"]) {
        const name = data[who].name;
        const buckets = [];
        for (const line of res.body.split("\n")) {
            if (line.startsWith("workflow_instance_e2e_seconds_bucket{") && line.includes(`tenant="${name}"`)
                && line.includes('status="COMPLETED"')) {
                const le = line.match(/le="([^"]+)"/)[1];
                buckets.push({ le: le === "+Inf" ? Infinity : Number(le), count: Number(line.split(" ").pop()) });
            }
        }
        buckets.sort((a, b) => a.le - b.le);
        if (buckets.length === 0) {
            console.warn(`no e2e histogram for ${name}`);
            continue;
        }
        const ms = (q) => `${Math.round(quantile(buckets, q) * 1000)} ms`;
        console.log(`engine e2e (ledger commit -> COMPLETED), ${who}: n=${buckets[buckets.length - 1].count} `
            + `p50=${ms(0.5)} p95=${ms(0.95)} p99=${ms(0.99)}`);
    }
}
