// k6 load test for the gateway's rate limiter.
//
// One signed-in user (operator: 30-request burst, refilling at 5/s on the `default` policy)
// runs two phases:
//   steady    4 req/s for 30 s, under the refill rate: nothing may be refused.
//   overload  20 req/s for 20 s, 4x the refill rate: the burst allowance goes first, then
//             about 5 of every 20 requests a second get through, and the rest are 429s that the
//             gateway answers itself, fast, without touching the ledger.
//
// Run against the Docker Compose stack (see the README):
//   k6 run loadtest/ratelimit.js
//   docker run --rm -i -e BASE_URL=http://host.docker.internal:8000 grafana/k6 run - <loadtest/ratelimit.js
//
// The thresholds make it a pass/fail check, not just a report: k6 exits non-zero if the limiter
// refuses steady traffic, lets an overload through, or is slow to say no.

import http from "k6/http";
import { check } from "k6";
import { Counter, Rate, Trend } from "k6/metrics";
import encoding from "k6/encoding";

const BASE_URL = __ENV.BASE_URL || "http://localhost:8000";
const USER = __ENV.USER_NAME || "operator";
const PASSWORD = __ENV.PASSWORD || USER;

/** Share of requests the limiter allowed, per scenario. */
const allowed = new Rate("allowed");
const limited = new Counter("rate_limited");
/** How fast the gateway says no: a 429 must never wait on the ledger. */
const refusalLatency = new Trend("refusal_latency", true);
/** For comparison: requests that went through to the ledger. */
const allowedLatency = new Trend("allowed_latency", true);
/**
 * Client-side p95 ceiling for a refusal. Measured from the client, it includes the network:
 * through Docker Desktop's host.docker.internal on a laptop that alone adds ~100 ms at p95,
 * so it's a variable. The gateway's own figure is the
 * spring_cloud_gateway_requests_seconds{status="TOO_MANY_REQUESTS"} histogram on :8001.
 */
const REFUSAL_P95_MS = Number(__ENV.REFUSAL_P95_MS || 250);

export const options = {
  scenarios: {
    steady: {
      executor: "constant-arrival-rate",
      rate: 4,
      timeUnit: "1s",
      duration: "30s",
      preAllocatedVUs: 5,
      maxVUs: 20,
    },
    overload: {
      executor: "constant-arrival-rate",
      startTime: "40s", // 10 s gap: the bucket is full again when it starts
      rate: 20,
      timeUnit: "1s",
      duration: "20s",
      preAllocatedVUs: 20,
      maxVUs: 60,
    },
  },
  thresholds: {
    // Every response is a 200 or a well-formed 429; no 5xx, no missing headers.
    checks: ["rate==1"],
    // Under the refill rate, nothing is refused.
    "allowed{scenario:steady}": ["rate>0.99"],
    // At 4x the refill rate: the 30-token burst plus 5/s for 20 s is 130 of 400, about a third.
    "allowed{scenario:overload}": ["rate>0.2", "rate<0.45"],
    // A refusal is one Redis round trip: typically a few ms. If 429s waited on the ledger
    // (the limiter after the upstream call, say) the median would be the ledger's.
    "refusal_latency": ["med<50", `p(95)<${REFUSAL_P95_MS}`],
  },
};

// 429 is an expected answer here, not a failed request.
http.setResponseCallback(http.expectedStatuses(200, 429));

export function setup() {
  const res = http.post(`${BASE_URL}/api/v1/auth/token`, null, {
    headers: { Authorization: `Basic ${encoding.b64encode(`${USER}:${PASSWORD}`)}` },
  });
  if (res.status !== 200) {
    throw new Error(`Could not sign in as ${USER}: HTTP ${res.status} ${res.body}`);
  }
  return { token: res.json("accessToken") };
}

export default function (data) {
  const res = http.get(`${BASE_URL}/api/v1/accounts?limit=1`, {
    headers: { Authorization: `Bearer ${data.token}` },
    tags: { name: "GET /api/v1/accounts" },
  });

  const ok = res.status === 200;
  allowed.add(ok);
  if (res.status === 429) {
    limited.add(1);
    refusalLatency.add(res.timings.duration);
  } else if (ok) {
    allowedLatency.add(res.timings.duration);
  }

  check(res, {
    "200 or 429": (r) => r.status === 200 || r.status === 429,
    "has RateLimit-* headers": (r) =>
      r.headers["Ratelimit-Limit"] !== undefined && r.headers["Ratelimit-Remaining"] !== undefined,
    "429 says when to retry": (r) => r.status !== 429 || Number(r.headers["Retry-After"]) >= 1,
    "429 is problem JSON": (r) =>
      r.status !== 429 || (r.headers["Content-Type"] || "").startsWith("application/problem+json"),
  });
}
