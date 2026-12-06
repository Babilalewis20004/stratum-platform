# Double-Entry Ledger & Reconciliation

An immutable, double-entry ledger with ledger rules enforced in **both** the application and PostgreSQL.

**Backend:** Java 21 · Spring Boot 4.2 · Spring Data JPA · Spring Security · Flyway · PostgreSQL 16 · Testcontainers · springdoc-openapi
**Portal:** React 19 · TypeScript 6 · Vite 8 · TanStack Query · React Router · client types generated from the OpenAPI spec

## Quick start

```bash
docker compose up -d --build          # Postgres, Redis, Kafka, ledger API, gateway, workflow engine, portal
```

Open **http://localhost:3000** and sign in as `operator`, `reconciler` or `auditor` (password = username, dev only).
Swagger UI: http://localhost:8000/swagger-ui.html · Spec: [`backend/openapi.json`](backend/openapi.json)

```
browser ─► :3000 nginx (portal) ─┐
curl    ─► :8000 gateway ◄───────┘──► :8080 ledger API ──► Postgres (ledger)
                │                          │ outbox relay
                └──► Redis (rate limits)   ▼
                                       Kafka ledger.events ──► :8090 workflow engine ──► Postgres (workflow)
```

The ledger stays reachable directly on :8080 for debugging. Everything else, including the portal, goes through the gateway.

Portal development with hot reload (with the gateway running on :8000):

```bash
cd frontend && npm install && npm run dev   # http://localhost:5173, proxies /api to the gateway on :8000
```

## Audit portal

| Page | What it shows |
|---|---|
| **Accounts** | Balances (newest first, keyset-paged), new-account form (Operator) |
| **Account** | Balance, normal side, and the append-only ledger history with each entry's signed effect |
| **Transaction** | Debit and credit legs with totals (the zero-sum check made visible); one-click reversal with its own idempotency key |
| **Transfer simulator** | Sends a transfer, then *Retry same key*, *5× in parallel* and *Change body, same key*. The response log shows one posting, replayed responses, and a 422 for key reuse |
| **Reconciliation** | CSV import with per-row errors, Run matching, and a work queue filtered by status |
| **Settlement** | Bank-vs-ledger comparison with the difference, manual match and write-off forms (sending `expectedVersion`), and the audit trail |
| **Rate limits** | Fires a burst of reads through the gateway, one after another or all at once, then probes once a second. A chart plots `RateLimit-Remaining` per request: the allowance draining, the `429`s with `Retry-After`, and the bucket refilling. Hover for each response, or open it as a table with request IDs |
| **Workflows → Instances** | One tenant's workflow instances (paste its API key; kept in `sessionStorage`), filtered by status, refreshing every 5 s |
| **Workflows → Instance** | Where it is, what it waits for, any retry in progress, a link to the ledger transaction that started it, and the timeline (live while it runs). Cancel, with a reason |
| **Workflows → Approvals** | The tenant's approval inbox: approve or reject with a comment, recorded under the signed-in user's name |
| **Workflows → Workflow admin** (Operator) | Tenants with live running/due counts and editable quotas; create a tenant and use its one-time key straight away; the dead-letter topic with each record's reason, who replayed it last, and replay / replay again / replay all new |
| **Labelling → Projects** (Operator) | Labelling projects and their pay terms, a create form (adaptive overlap, pay), and labellers: register one (key shown once, or label as them straight away) and set the ledger account each is paid into |
| **Labelling → Project** (Operator) | Live counts, JSONL import checked in the browser first, Krippendorff's alpha with its reading, gold accuracy with Wilson intervals, Dawid-Skene, disputes resolved in place, payouts (run, retry, link to the ledger transaction), results download |
| **Labelling → Label** | The labeller's own screen, with their `lb_` key: classify by button or number key, or select spans in the text; skip; their payouts |

How the portal stays honest:

- **Exact types end to end:** `npm run generate:api` turns `backend/openapi.json` into `src/api/schema.d.ts`. The backend publishes every response field as required, and marks only genuinely nullable ones as `T | null` (`@ApiNullable`), so TypeScript knows exactly what can be missing. `Idempotency-Key` is a *required* typed header, so a transfer call that forgets it doesn't compile.
- **CI drift checks:** the backend job fails if `openapi.json` doesn't match the code, and the frontend job fails if `schema.d.ts` doesn't match `openapi.json`.
- **Money never touches floating point:** amounts stay integer minor units. Formatting and parsing use string and BigInt arithmetic, decimals per currency come from `Intl` (JPY has 0), and input with too many decimals is rejected, not rounded.
- **Sessions:** the JWT is held in `sessionStorage` (cleared when the tab closes) and dropped on expiry or on any 401. The API's 401 carries a `Bearer` challenge, never `Basic`, so a wrong password shows the portal's own message instead of the browser's native login pop-up.
- **Same origin:** nginx serves the built portal and proxies `/api`, as does Vite in development (to the gateway on `:8000`), so the API needs no CORS configuration. `/wf/` goes to the workflow engine the same way, and `/lb/` to the labelling platform.
- **One sign-in for both services:** the workflow engine verifies the ledger's own JWTs, so the operator pages send the portal's existing session token. Tenant pages use the tenant's API key instead; nothing is stored beyond the tab.

## Users, roles and authentication

Users live in the `app_users` table. In development, one user per role is created at startup (`ledger.security.bootstrap-users=true`). Turn that off anywhere real.

| User / password (dev) | Role | Can |
|---|---|---|
| `operator` / `operator` | OPERATOR | Create accounts, post transfers and reversals |
| `reconciler` / `reconciler` | RECONCILER | Import settlements, run matching, resolve discrepancies |
| `auditor` / `auditor` | AUDITOR | Read everything, change nothing |

Every role can read. The person who moves money is not the person who signs off reconciliation (separation of duties). Two ways to authenticate:

- **HTTP Basic**, for scripts and curl: `curl -u operator:operator …`
- **Bearer JWT** (HS256, 1 hour), for the portal: `POST /api/v1/auth/token` with Basic credentials returns `{accessToken, expiresIn, roles}`. Then send `Authorization: Bearer <token>`.

Set `JWT_SECRET` (at least 32 bytes) outside development.

```bash
# create accounts, then deposit 100.00 GBP into Alice's customer account
curl -u operator:operator -H 'Content-Type: application/json' localhost:8080/api/v1/accounts \
  -d '{"ownerName":"Cash at bank","accountType":"ASSET","currency":"GBP"}'
curl -u operator:operator -H 'Content-Type: application/json' -H 'Idempotency-Key: 7f9c…' \
  localhost:8080/api/v1/transfers \
  -d '{"debitAccountId":"<cash>","creditAccountId":"<alice>","amountMinorUnits":10000,"currency":"GBP","referenceCode":"DEP-1"}'

# undo it: posts mirror-image entries and marks the original REVERSED
curl -u operator:operator -H 'Idempotency-Key: 2b1e…' -X POST localhost:8080/api/v1/transactions/<id>/reversals
```

## Idempotency

Money-moving POSTs (`/transfers`, `/transactions/{id}/reversals`) require an `Idempotency-Key` header, scoped per authenticated client.

| Situation | Result |
|---|---|
| First request | Executes and returns `201` with `Idempotent-Replayed: false` |
| Retry with same key and same body | Original response replayed byte-for-byte, with `Idempotent-Replayed: true`. Nothing is posted again |
| Same key, different body or operation | `422 idempotency-key-reused` |
| Concurrent duplicates | The second waits for the first to commit, then replays its response |
| First attempt failed (e.g. insufficient funds) | The key is not consumed, so a retry runs again |
| Header missing | `400` |

**How it works:** the key row is claimed with `INSERT … ON CONFLICT DO NOTHING` in the **same database transaction** as the ledger posting. The key and its effect commit or roll back together. Postgres makes a concurrent duplicate wait on the unique index, so no "in-progress" state or lock timeout is needed. Keys expire after 24h (`ledger.idempotency.ttl`).

## Reconciliation

Settlements are what the bank says happened. They are matched against journal transactions, which are what the ledger says happened.

**Getting settlements in** (both paths are idempotent on `(source, external_reference)`):

- **CSV upload:** `POST /api/v1/settlements/imports?source=DEMO_BANK` (multipart `file`), as RECONCILER. Header:
  `external_reference,ledger_reference,currency,amount_minor_units,settlement_date` (`ledger_reference` is optional). Bad rows are rejected one by one with a reason, and good rows still import. Re-uploading a file only counts duplicates.
- **Signed webhook:** `POST /api/v1/webhooks/settlements/{source}` with
  `X-Webhook-Timestamp: <epoch seconds>` and `X-Webhook-Signature: sha256=<hex HMAC-SHA256(secret, timestamp + "." + body)>`.
  The signature is checked against the raw body before parsing, in constant time. Timestamps older than 5 minutes are refused (replay protection). A re-delivery returns `200 duplicate`; the same reference with different details returns `409`.

**Matching** runs after every import, and on demand via `POST /api/v1/reconciliation/runs`:

1. **Reference pass:** the bank echoed our `reference_code`. An exact currency and amount match is MATCHED. Otherwise the settlement becomes a DISCREPANCY: `AMOUNT_MISMATCH`, `CURRENCY_MISMATCH`, `TRANSACTION_REVERSED`, `ALREADY_MATCHED` or `AMBIGUOUS`, linked to the candidate transaction.
2. **Amount + date pass:** exactly one unmatched, POSTED, non-reversal transaction with the same amount within ±2 days is MATCHED. Several is `AMBIGUOUS`. None leaves the settlement UNMATCHED, and a later run retries it, because the ledger posting may not exist yet.

**Resolving the queue** (`GET /api/v1/settlements?status=DISCREPANCY&status=UNMATCHED`):

- `POST /settlements/{id}/match {transactionId, expectedVersion, note}`: currency must agree, and an amount difference needs a note (e.g. a bank fee).
- `POST /settlements/{id}/write-off {expectedVersion, note}`: closes an item that will never match.
- `expectedVersion` gives optimistic locking. If anyone changed the item since you loaded it, you get `409` rather than silently overwriting their decision.
- `GET /settlements/{id}/events` is the append-only audit trail (who did what, when).

**Concurrency:** all writers of `matched_transaction_id` (the engine and manual matches) take one Postgres advisory lock, so two matchers can never claim the same transaction. `UNIQUE (matched_transaction_id)` is the backstop. A test fires 8 concurrent manual matches at one transaction: exactly one wins.

## Ledger history and pagination

`GET /api/v1/accounts` and `GET /api/v1/accounts/{id}/entries` (the audit trail, with each entry's signed effect on the balance) are newest first. Settlements are oldest first, because they form a work queue. All use **keyset pagination**: pass `nextCursor` back as `?cursor=`. Each page is `WHERE (created_at, id) < cursor ORDER BY … LIMIT n+1` on a composite index, so page 10 000 costs the same as page 1, and rows inserted while you page don't cause gaps or duplicates.

## Events (transactional outbox)

State changes append an event to `outbox_events` **in the same database transaction**: `journal.transaction.posted`, `journal.transaction.reversed`, `settlement.matched`, `settlement.discrepancy_flagged` and `settlement.written_off`. A relay polls with `FOR UPDATE SKIP LOCKED` and hands events to an `OutboxPublisher`, chosen with `ledger.outbox.publisher`:

- `log` (the default, so tests and local runs need no broker) logs each event.
- `kafka` (in Docker Compose) publishes to the `ledger.events` topic and **waits for the broker's acknowledgement** (`acks=all`, idempotent producer) before marking the row published. If Kafka is down the row stays unpublished and the batch stops, so events are retried in order.

The record key is the aggregate ID, so every event about one transaction or settlement lands on one partition, in order. The value is a self-describing envelope, and `event-id` and `event-type` are repeated as headers:

```json
{"eventId": "…", "eventType": "journal.transaction.posted", "aggregateType": "JournalTransaction",
 "aggregateId": "…", "occurredAt": "2026-12-05T16:00:00Z", "payload": { "…the transaction, with its entries…" }}
```

Delivery is at-least-once (a crash after the broker's ack but before the row is marked means a resend); consumers de-duplicate on `eventId`.

## API gateway and distributed rate limiter (`gateway/`)

Spring Cloud Gateway (reactive, Netty) in front of the ledger. Rate limiting uses its own **token buckets and sliding windows in Redis**, so every gateway instance enforces one shared limit.

```bash
curl -i -u auditor:auditor localhost:8000/api/v1/accounts
# Gateway-RateLimit-Policy: default   RateLimit-Limit: 30   RateLimit-Remaining: 29   RateLimit-Reset: 1
```

Over the limit, the gateway answers **`429`** itself and the ledger never sees the request. The response carries `Retry-After`, the `RateLimit-*` headers and the same RFC 9457 problem JSON the ledger uses. API docs aren't limited, and paths outside the routes are `404` without being proxied.

### Policies per route

Each route picks a policy, and a request must pass **every** limit in it that applies to the caller ([`application.yml`](gateway/src/main/resources/application.yml)):

| Policy | Routes | Limits | Why |
|---|---|---|---|
| `auth` | `POST /auth/token` | sliding window: 20/min per IP, 5/min per credential | Each attempt costs the ledger a bcrypt check. Password guessing needs a strict quota |
| `money` | `POST /transfers`, `POST /transactions/*/reversals` | per IP 60 (10/s); per client 10 (2/s) **and** 300/min; **global** 200 (100/s) | Postings lock account rows. The global cap protects total posting throughput |
| `bulk` | `POST /settlements/imports`, `POST /reconciliation/runs` | per client 6/min, global 30/min | These scan whole tables |
| `default` | everything else under `/api` | per IP 120 (20/s); per client 30 (5/s), **auditors 60 (10/s)** | Auditors page through history in bulk |

**The two algorithms:**

- **Token bucket:** a burst up to *capacity*, then a sustained *refill* rate. Good for smoothing ordinary traffic.
- **Sliding-window log:** at most *N* in **any** window, stored as one sorted-set entry per request. It has no boundary burst: a fixed window lets a client fit 2N requests into a short span by straddling the reset, and the tests show a sliding window doesn't. Memory is O(N) per key, so capacity is capped at 10,000, and above that a token bucket is the right tool.

### Who the caller is

- **Bearer tokens are verified at the edge**, using the ledger's HS256 secret and issuer. A valid token buckets the caller by its **subject**, so logging in again for a fresh token doesn't reset anyone's allowance. Its `roles` select role-specific limits.
- **An invalid Bearer token (forged, expired, wrong issuer, malformed) is refused at the edge with `401`** before rate limiting, so it costs one HMAC check and no Redis or ledger work. The response matches the ledger's own 401 (`WWW-Authenticate: Bearer`, the same problem type), so the portal handles both the same way and signs the user out.
- **HTTP Basic** is forwarded, since only the ledger can check passwords. Until then it is the pseudo-role `UNVERIFIED`, bucketed by a **hash of the `Authorization` header**, never by the name in it:
  - `Basic operator:wrong` can't drain the real operator's bucket.
  - Inventing new credentials does get a fresh per-client bucket, which is why every policy also has a per-IP limit.
- **`X-Forwarded-For` is trusted only as far as configured** (`TRUSTED_PROXIES`, 1 behind the portal's nginx). The gateway reads the entry appended by the outermost trusted proxy; anything further left is client-supplied and ignored. The gateway must therefore only be reachable through that proxy (port 8000 is published for local use only).

### How the limiter works ([`rate_limit.lua`](gateway/src/main/resources/scripts/rate_limit.lua))

- **One atomic Lua call per request, covering every limit.** It refills or trims each limit, checks it, and charges it. With no read-then-write gap, concurrent requests on any number of instances can't both take the last slot.
- **All-or-nothing.** Every limit is charged only if *every* limit has room. A request refused by the per-client window costs nothing in the per-IP bucket.
- **Redis's clock (`TIME`), never the gateway's.** Instances with skewed clocks still agree.
- **Unique window entries.** Entries are named `<µs timestamp>-<position>`, so hundreds of requests in the same microsecond can't collapse into one entry and undercount.
- **No timers, bounded memory.** Buckets are computed lazily from the elapsed time, and every key expires as soon as it would be empty or full again.
- **If Redis is down or slower than 250 ms:** `fail-open: true` (default) passes traffic through unlimited and logs it, favouring availability. `fail-open: false` answers `503`, favouring protection. The gateway starts either way.

### Changing limits at runtime

Use this during an incident. Permanent changes belong in `application.yml`, reviewed like code.

```bash
curl localhost:8001/admin/ratelimits                       # policies in force, marking overrides
curl -X PUT localhost:8001/admin/ratelimits/money -H 'Content-Type: application/json' \
  -d '{"limits":[{"key":"client","algorithm":"sliding-window","capacity":2,"window":"PT1M"}]}'
curl -X DELETE localhost:8001/admin/ratelimits/money       # back to the default
```

- **Storage and propagation:** overrides are stored in Redis and announced over **pub/sub**, so every instance applies them within milliseconds. Each instance also **re-reads every 10 s**, because pub/sub drops messages sent while it is reconnecting. A new instance loads the overrides already in force. If Redis is unreachable, the last overrides seen stay in force.
- **Validation:** an override is validated before it's stored. A typo, an unknown field or an impossible limit (cost > capacity) gets a `400` explaining why, and changes nothing. A corrupt stored override is ignored, and the default stays in force.
- **Audit:** every change, and every rejected change, is logged.
- **Private by construction:** the API exists **only on the management port**, and a test checks it's `404` on the public one. It is registered in the management child context and excluded from component scanning, so merging the two ports would remove the API rather than expose it. **Never publish port 8001 outside development.**

### When the ledger is slow or failing

Each ledger route runs three filters, in this order:

1. **Rate limit.** Refused requests never reach the circuit breaker. A flood of `429`s counted as successes would dilute the failure rate and hide a failing ledger, and a test proves they don't count.
2. **Circuit breaker** (Resilience4j), **one for the ledger** shared by every route, because it tracks the health of the upstream:
   - **What counts as a failure:** timeouts, connection errors and `502`/`503`/`504`. A ledger **`500` is passed through untouched** and doesn't count: it's an application bug on one endpoint, and it must not take every route down with it.
   - **When it opens:** at 50% failures over the last 20 calls (once there are at least 10). While open, requests are answered at once for 10 s, so the ledger isn't buried while it recovers. Then 3 trial calls decide whether it closes again.
   - **Logging:** state changes are logged.
3. **Retry, for GETs only, and only on connection failures**, where the request certainly never reached the ledger. A `503` or a timeout is never retried.

**Timeouts per route:** login 5 s (it includes a bcrypt check), reads 5 s, money 10 s, imports and matching runs 60 s.

**Every failure is explained in problem JSON:**

| Situation | Response |
|---|---|
| Circuit open | `503 upstream-unavailable`, `Retry-After: 10` |
| Ledger too slow | `504 upstream-timeout`. For a POST: *"The request may still have been applied: retry with the same Idempotency-Key, which makes a retry safe."* The ledger's idempotency keys are what make a gateway timeout recoverable for money |
| Ledger unreachable, or answered `502`/`503`/`504` | `503 upstream-unavailable` |

### Request IDs and access logs

- **Assigning the ID:** every request gets an `X-Request-Id`. A well-formed one from the caller (`[A-Za-z0-9._:-]{1,64}`) is kept so a client's trace ID carries through. Anything else is replaced, so a newline can't forge a log line.
- **Where the ID goes:**
  - The gateway forwards it.
  - The ledger puts it in **every log line** for that request (MDC plus `logging.pattern.correlation`) and in **every problem body**.
  - It comes back on every response, including the gateway's own `401`/`429`/`503`/`504`.
  - The portal shows it under each error as *Reference*, so a user can quote it to support.
- **The gateway's access log:** one line per request on the `gateway.access` logger, written however the request ended. A request the client abandoned is logged as `499`. Query strings and credentials are never logged:

```
requestId=6f1c… method=POST path=/api/v1/transfers status=504 durationMs=10003 route=ledger-money
  client=sub:operator ip=172.19.0.1 ratelimit=money:allowed upstream=timeout
```

### Metrics (Prometheus on the management port)

`curl localhost:8001/actuator/prometheus`. The management port is never exposed publicly, so metrics sit beside the admin API rather than on `:8000`.

| Metric | Tags | Answers |
|---|---|---|
| `gateway_ratelimit_decisions_total` | `policy`, `outcome` (`allowed`, `limited`, `bypassed`, `unavailable`) | Who is being refused, and is the limiter degraded? `bypassed` counts requests let through unlimited while Redis was down (fail-open) |
| `gateway_ratelimit_check_seconds` (histogram) | `policy`, `result` (`ok`, `error`, `timeout`) | What the atomic Redis check adds to every request |
| `spring_cloud_gateway_requests_seconds` (histogram) | `routeId`, `status`, `outcome`, `httpMethod` | Latency and status per route, including the responses the gateway gave itself (`429`, fallbacks) |
| `gateway_upstream_fallbacks_total` | `outcome` (`circuit-open`, `timeout`, `unreachable`, `upstream-503`, …) | Why calls never got a ledger answer |
| `resilience4j_circuitbreaker_state`, `_calls_seconds`, `_failure_rate` | `name=ledger`, `state` / `kind` | Breaker state and what it counted |

All carry `application=gateway`. The latency metrics publish histogram buckets rather than precomputed percentiles, so p95 can be aggregated across instances:

```promql
# share of requests refused, per policy
sum by (policy) (rate(gateway_ratelimit_decisions_total{outcome="limited"}[5m]))
  / sum by (policy) (rate(gateway_ratelimit_decisions_total[5m]))
# p99 of the Redis check, all instances
histogram_quantile(0.99, sum by (le) (rate(gateway_ratelimit_check_seconds_bucket[5m])))
# alert: the limiter is failing open
sum(rate(gateway_ratelimit_decisions_total{outcome="bypassed"}[1m])) > 0
```

### Load test ([`loadtest/ratelimit.js`](loadtest/ratelimit.js), k6)

One signed-in user runs two phases against the Compose stack:

1. **Steady:** 4 requests/s for 30 s, under the 5/s refill rate.
2. **Overload:** 20 requests/s for 20 s, four times the refill rate.

The thresholds turn the report into a pass/fail check:

- Steady traffic is never refused.
- Under overload, the 30-token burst plus 5/s gets through: between 20% and 45% of requests.
- Every response is a `200` or a well-formed `429` (headers, `Retry-After`, problem JSON).
- A refusal is fast, because a `429` never waits on the ledger: a median under 50 ms, and a p95 under `REFUSAL_P95_MS` (250 ms by default; client-side timings include the network, which on Docker Desktop alone adds ~100 ms at p95). The gateway's own view is the `TOO_MANY_REQUESTS` series of `spring_cloud_gateway_requests_seconds`.

A run on a laptop (Docker Desktop): steady 120/120 allowed; overload **130 of 401** allowed, exactly the 30-token burst plus 5/s × 20 s. Server-side, a `429` took p95 ≤ 45 ms against p95 ≤ 134 ms for a request that reached the ledger.

```bash
k6 run loadtest/ratelimit.js
# or without installing k6:
docker run --rm -i -e BASE_URL=http://host.docker.internal:8000 grafana/k6 run - <loadtest/ratelimit.js
```

### Tests (75, real Redis via Testcontainers)

- **Two gateway instances** (separate connection pools) fire 400 concurrent requests at a 50-slot limit, once for each algorithm. Exactly 50 are allowed, and the window holds exactly 50 entries.
- **Algorithm behaviour:**
  - The token bucket: burst, then continuous refill, then `Retry-After` for a multi-token cost. A lowered capacity applies immediately.
  - The sliding window: an exact quota with **no boundary burst**, and `Retry-After` set to when the oldest entry ages out.
  - Mixed limits are all-or-nothing, and idle keys expire.
- **Identity:**
  - Valid, forged, expired and foreign-issuer tokens.
  - Several tokens for one user share one allowance.
  - Basic credentials are hashed.
  - `X-Forwarded-For` is honoured only from trusted proxies.
- **Over HTTP against a stub ledger:**
  - Route policies (money, login quota, bulk).
  - Role limits.
  - `429`s never reach the upstream.
  - Credential rotation and `X-Forwarded-For` spoofing still hit the per-IP limit.
- **Overrides:**
  - A change spreads to another instance through pub/sub alone, and through polling alone when the message is lost.
  - Admin API validation.
  - The API is absent on the public port.
- **Redis unreachable:** fail-open returns `200` without headers, fail-closed returns `503`, and the gateway still starts.
- **Upstream** (with a stub ledger that can be made slow or failing):
  - Timeouts give `504`, with idempotent-retry advice on a POST.
  - A ledger `500` passes through and never trips the breaker.
  - Repeated `503`s open the circuit. While open, the ledger receives nothing. It recovers through half-open.
  - `429`s are never counted by the breaker.
  - An unreachable ledger gives `503`.
  - The fallback can't be called directly.
- **Edge authentication:** forged, expired, foreign and garbage tokens get `401` with no ledger call and no Redis key. Basic credentials are still forwarded.
- **Request IDs and access log:**
  - The ID is generated, kept or replaced, forwarded, and not duplicated by the ledger's echo.
  - It appears in gateway error bodies.
  - Each request gets exactly one access-log line, with the original path even after a fallback, and nothing from the query string or the token.
- **Metrics,** scraped from the management port after real traffic: allowed and limited counts per policy, the Redis check histogram, per-route timers including `429`s, the breaker state, fallbacks by reason, and no `/actuator/prometheus` on the public port.

## Workflow engine (`workflow/`)

A multi-tenant service that runs workflows in response to ledger events. Tenants upload workflow definitions as JSON; each ledger event from Kafka starts an instance of every definition it matches.

```bash
# create a tenant (operator only; the API key is shown once)
curl -s -X POST localhost:8090/admin/tenants -H 'X-Admin-Token: dev-only-admin-token-change-me' \
     -H 'Content-Type: application/json' -d '{"name": "acme"}'
# → {"id": "…", "name": "acme", "apiKey": "wf_…"}

# upload a definition: review every transfer of 1,000.00 or more
curl -s -X POST localhost:8090/api/v1/definitions -H "Authorization: Bearer $KEY" \
     -H 'Content-Type: application/json' -d @large-transfer-review.json
curl -s localhost:8090/api/v1/instances -H "Authorization: Bearer $KEY"
```

### Definitions

```json
{
  "name": "large-transfer-review",
  "trigger": {
    "event": "journal.transaction.posted",
    "when": [
      { "path": "/entries/0/amountMinorUnits", "op": "gte", "value": 100000 },
      { "path": "/reversesTransactionId", "op": "exists", "value": false }
    ]
  },
  "steps": [
    { "id": "review",  "type": "approval", "timeout": "P1D",
      "on": { "approved": "done", "rejected": "reverse", "timeout": "reverse" } },
    { "id": "reverse", "type": "ledger.reverse", "next": "done" },
    { "id": "done",    "type": "end" }
  ]
}
```

- **Step types:**
  - `approval`: a person decides, with an optional `timeout`.
  - `wait`: pauses for a `duration`.
  - `branch`: picks the first case whose conditions hold, else `otherwise`.
  - `ledger.reverse`: reverses the transaction that started the workflow.
  - `ledger.transfer`: moves `amount` from the `debit` to the `credit` account (in `currency`, by default the event's). Each field is a fixed `{"value": …}` or `{"path": "/…"}` read from the event. If the workflow later fails or is cancelled, the transfer is undone (see [Sagas](#sagas-undoing-completed-steps)).
  - `fail`: stops the workflow as `FAILED` with a `reason`, undoing its transfers first.
  - `end`: finishes the workflow.
- **Conditions** test the event's payload by JSON Pointer with `eq`, `ne`, `gt`, `gte`, `lt`, `lte`, `in` and `exists`. They are not an expression language: tenants can compare values but never run code. Numbers compare by value; a missing field fails every test except `exists: false`.
- **Validation** reports every problem at once, each with its path (`steps[0].on.rejected: is required`):
  - Unknown fields are errors, so a typo like `tiemout` is reported rather than ignored.
  - Every reference must resolve, and every step must be reachable from the first.
  - **Cycles are rejected**, so every run finishes.
  - Durations are ISO-8601, at most 90 days.
- **Versions:** uploading an existing name adds version *n*+1. Stored versions are immutable (a database trigger). The newest version handles new events, while instances keep the version they started on. If the newest version listens for a different event, older versions stop firing.
- **Guard against your own reversals.** A reversal is itself a `journal.transaction.posted` event, with the same amount. Without the `reversesTransactionId exists false` condition above, the review workflow would start again on the reversal it just made (found in the end-to-end smoke test, where an unguarded tenant did exactly that).

### Exactly-once effects from at-least-once delivery

Kafka redelivers records after a crash or a consumer-group rebalance. For each event, in **one database transaction**, the engine:

1. Inserts it into `inbox_events`, keyed by the ledger's `eventId`. If it's already there, this is a redelivery and nothing else happens.
2. Starts an instance of each matching definition. `UNIQUE (definition_id, event_id)` is a second line of defence.

The offset is committed only after that transaction commits (`ack-mode: record`). A crash in between means a redelivery that the inbox absorbs. The inbox and the instances can never disagree.

### When an event can't be processed

| Failure | Handling |
|---|---|
| Malformed record (not a ledger envelope) | Straight to `ledger.events.dlt`, with the original topic, partition, offset and the exception in headers. Later events keep flowing |
| Database unavailable | Retried with exponential backoff (up to 30 s apart) for as long as it takes. The partition waits, so order is kept and nothing is lost |
| Anything else (a bug) | Three tries, then the dead-letter topic, so one bad event can't stall the engine |

Once the cause is fixed, the operator replays parked records:

```bash
curl -s localhost:8090/admin/dead-letters -H 'X-Admin-Token: …'                        # newest first: why each was parked, how often replayed
curl -s -X POST localhost:8090/admin/dead-letters/0/17/replay -H 'X-Admin-Token: …'    # one record (force=true to replay it again)
curl -s -X POST localhost:8090/admin/dead-letters/replay -H 'X-Admin-Token: …'         # every record never replayed
```

A replay republishes the original value to its original topic with its original key, so it lands on its aggregate's partition. Every replay is logged in `dead_letter_replays`. Replaying is always safe: the inbox ignores an event it has already processed, so a record replayed twice starts its workflows once. A record that is still broken is simply parked again.

### Running instances

Engine nodes share nothing but the database. Each instance row says when it is next due (`due_at`) and what state it is in:

| Status | Meaning |
|---|---|
| `PENDING` | Ready to run its current step at `due_at`: now, after a timer, or after a retry backoff |
| `WAITING` | Waiting for an approval decision; `due_at` is the timeout |
| `RUNNING` | Leased by one worker until `due_at` |
| `COMPENSATING` | Failed or cancelled, and undoing its completed transfers before it ends |
| `COMPLETED`, `FAILED`, `CANCELLED` | Finished |

- **Claiming:** every 500 ms a node claims as many due instances as it has free workers, in one short transaction:
  1. It locks the rows of the tenants that have due work, with `FOR NO KEY UPDATE SKIP LOCKED`. Claims for one tenant therefore never overlap, and a tenant another node is claiming for right now is skipped, not waited for.
  2. Each tenant gets its free slots: its quota (`max_concurrent`, default 10) minus its live leases. **The quota is exact across any number of nodes.**
  3. It deals round-robin: every tenant's oldest due instance, then every tenant's second, and so on. **A tenant with 10,000 due instances gets the same turn as one with 2**, where plain oldest-first would starve the second.
  4. It leases them with `UPDATE … FROM (SELECT … FOR UPDATE SKIP LOCKED)`: `status = RUNNING`, a fresh `lease_token`, a 60 s lease.
- **A race the tests caught:** step 2 originally counted live leases in the same statement that took the tenant locks. Under `READ COMMITTED` that statement's snapshot predates the lock, so a claim that committed in between was invisible and the quota overran: 6 running instead of 3. Counting in a separate statement after the lock fixed it. The eight-engine quota test now runs ten times per build.
- **Checkpoints:** an instance runs step after step until it must wait, retry, fail or finish, and the result of every step is written in its own transaction. A crash repeats at most the step that was in progress, and every step is safe to repeat.
- **Fencing:** every checkpoint locks the row and checks that it is still `RUNNING` with *this worker's* `lease_token`. If a worker stalls past its lease, another worker claims the instance (history: `RECOVERED`, naming the previous owner), and the stale worker's writes are refused rather than applied twice.
- **Retries:** a failing step is retried after 1 s, 2 s, 4 s … (capped at 5 min, or the ledger's `Retry-After`), and fails the instance after 6 attempts, with the error kept in `lastError`.
- **Timers and timeouts** are just `due_at` in the future; a `Clock` is injected, so tests move time forward instead of sleeping.

### Approvals

```bash
curl -s "localhost:8090/api/v1/approvals?status=PENDING" -H "Authorization: Bearer $KEY"
curl -s -X POST localhost:8090/api/v1/approvals/$ID/decision -H "Authorization: Bearer $KEY" \
     -H 'Content-Type: application/json' -d '{"decision": "reject", "decidedBy": "ana", "comment": "unknown beneficiary"}'
```

- Reaching an `approval` step opens one approval (`UNIQUE (instance_id, step_id)`, so a repeated step finds the existing one).
- A decision and the step's own "now wait" checkpoint both lock the instance row first, so a decision that arrives while the step is running still wakes the instance. A second decision is a `409`.
- An undecided approval expires at its timeout and takes the `timeout` path.

### Sagas: undoing completed steps

```json
"steps": [
  { "id": "hold",    "type": "ledger.transfer", "debit": { "value": "<customer>" }, "credit": { "value": "<suspense>" },
    "amount": { "path": "/entries/0/amountMinorUnits" }, "next": "review" },
  { "id": "review",  "type": "approval", "timeout": "P1D",
    "on": { "approved": "release", "rejected": "refuse", "timeout": "refuse" } },
  { "id": "release", "type": "ledger.transfer", "debit": { "value": "<suspense>" }, "credit": { "value": "<payee>" },
    "amount": { "path": "/entries/0/amountMinorUnits" }, "next": "done" },
  { "id": "refuse",  "type": "fail", "reason": "rejected in review" },
  { "id": "done",    "type": "end" }
]
```

- When a `ledger.transfer` completes, the checkpoint that records it also records its undo in `compensations`. **A step's effect is registered for undoing if and only if the step counted.**
- An instance stops when a step fails for good, retries run out, a `fail` step is reached, or someone cancels it. If it has transfers to undo, it goes `COMPENSATING` instead of ending, and reverses them newest first:
  - Each reversal is retried with backoff like any step, with its own idempotency key (`instanceId:stepId:compensate`).
  - A transaction that is already reversed counts as undone.
  - Then the instance ends as `FAILED` or `CANCELLED`, and `lastError` keeps the reason it stopped.
- If the ledger refuses a reversal, the instance ends `FAILED` with `COMPENSATION_FAILED` in its timeline, saying how many steps are left for an operator. A saga can't always undo itself, and it says so instead of hiding it.
- **Cancelling mid-step:** if a worker is running a step when the cancel arrives, the cancel is only recorded (`202`, `cancelRequested: true`). The worker's next checkpoint writes the step's result, including a transfer it just made, and then applies the cancel. So the transfer is undone too. Taking the lease away at once would have lost track of it.

Live run against the real ledger: a customer holding £1,000.00 pays £10.00, which starts the workflow. `hold` moves £25.00 to suspense (customer £965.00), and a reviewer rejects. The timeline then reads `COMPENSATING → UNDONE hold → COMPENSATED → FAILED`, with the customer back at £990.00 and suspense at £0.00.

### Calling the ledger

`ledger.reverse` calls `POST /api/v1/transactions/{id}/reversals`, and `ledger.transfer` calls `POST /api/v1/transfers`. Both send an `Idempotency-Key` derived from the instance and step (`UUID.nameUUIDFromBytes(instanceId:stepId)`), so a step repeated after a crash replays the ledger's first answer instead of posting twice.

| Ledger answer | Outcome |
|---|---|
| `201`, or a replay of the same key | Posted; next step |
| `409`, and the transaction is already `REVERSED` | Done already; next step |
| Any other `409` or `4xx` | The instance fails with the ledger's reason |
| `401` | Token dropped, retried at once with a fresh one |
| `408`, `429`, `5xx`, timeout, connection refused | Retried with backoff (honouring `Retry-After`) |

### Instance API

- `GET /api/v1/instances/{id}`: status, current step, `dueAt`, `attempts`, `lastError`, `cancelRequested`, `completedAt`.
- `GET /api/v1/instances/{id}/history`: the append-only timeline (`STARTED`, `STEP_COMPLETED`, `TIMER_SET`, `WAITING`, `APPROVAL_DECIDED`, `RETRY_SCHEDULED`, `RECOVERED`, `CANCEL_REQUESTED`, `COMPENSATING`, `UNDONE`, `COMPENSATED`, `COMPENSATION_FAILED`, `COMPLETED`, `FAILED`, `CANCELLED`).
- `POST /api/v1/instances/{id}/cancel`:
  - `200` if it stopped (or started undoing its transfers) at once.
  - `202` if a step is running; it stops when that step finishes.
  - `409` once it has finished or is already compensating.

### Tenants and row-level security

- Each tenant has an API key (`wf_` plus 256 random bits). Only its SHA-256 is stored, and the key is shown once.
- Every query is scoped to the caller's tenant in the code: another tenant's definition or instance is a `404`.
- **Postgres enforces the same separation, as a second barrier:**
  - The service connects as `workflow_app`, a role that owns nothing and has no `BYPASSRLS`. Flyway migrates as the owner, on its own connection.
  - Every table has a policy. Tables without a tenant column follow their instance: history, compensations, and the ledger events that started one of the tenant's instances.
  - Each connection checkout sets `workflow.tenant_id` or `workflow.system` from the thread's scope, which is only ever set at a trust boundary:

    | Scope | Set by |
    |---|---|
    | The tenant | The API key that authenticated the request, or the tenant of the instance a worker runs |
    | System | Claiming, Kafka intake, operator endpoints |

  - **With no scope, Postgres shows no rows and refuses every write**, so a missed boundary fails closed. Changing scope inside a transaction is refused.
  - `workflow_app` has no `DELETE` on any table, and no `UPDATE` on definitions or history.
  - This guards against application bugs (a query missing `where tenant_id = ?`). It doesn't guard against SQL injection, which could set the scope itself; that is the parameterised queries' job.
- **Quotas:** `PUT /admin/tenants/{id}/quota {"maxConcurrent": 5}`. `GET /admin/tenants` shows each tenant's quota, its running instances and its backlog of due ones.
- **Operators** reach `/admin/**` in either of two ways:
  - signed in to the ledger: `Authorization: Bearer <ledger JWT>` with the `OPERATOR` role. The engine verifies the signature (HS256, the ledger's secret), the issuer and the expiry, the way the gateway does. This is what the portal sends.
  - `X-Admin-Token`, the shared secret, for scripts.

  A valid token without the role is `403`; a forged, expired or foreign-issuer token, or a tenant key, is `401`. Dead-letter replays record who did them: the ledger username, or `admin-token`.

### Metrics (Prometheus on the management port)

`curl localhost:8091/actuator/prometheus`. Like the gateway's, the management port is never exposed publicly (nor proxied by the portal). Everything carries `application=workflow`. Histograms publish buckets, so percentiles aggregate across instances.

| Metric | Tags | Answers |
|---|---|---|
| `workflow_instance_e2e_seconds` (histogram) | `tenant`, `status` | From the ledger committing the transaction to the instance finishing: what a tenant actually waits |
| `workflow_event_lag_seconds` (histogram) | | From the ledger's commit to the engine taking the event in (outbox relay + Kafka + intake) |
| `workflow_claim_delay_seconds` (histogram) | | From an instance coming due to a worker claiming it: the engine's own queueing |
| `workflow_instances_current` (gauge) | `tenant`, `state` (`due`, `running`, `waiting`) | Each tenant's backlog right now (refreshed every 5 s) |
| `workflow_steps_seconds` | `type`, `outcome` | Step latency, and how often steps advance, retry or fail |
| `workflow_ledger_calls_seconds` | `operation`, `result` (`posted`, `refused`, `unavailable`, …) | Is the ledger slow or down, from the engine's side? |
| `workflow_claim_seconds`, `workflow_instances_claimed_total`, `workflow_leases_recovered_total` | | Claim cost and batch size; workers that died holding a lease |
| `workflow_instances_started_total`, `_finished_total` | `tenant`, `definition` (`status`) | Throughput per tenant and workflow |
| `workflow_events_total`, `workflow_dead_letters_total`, `workflow_retries_total`, `workflow_compensations_total` | `result` / `action` / `phase` | Duplicates absorbed by the inbox, events parked and replayed, retries, undo steps left for an operator |

Counts that describe database changes are recorded after the commit, so a rolled-back transaction never shows up.

### Load test ([`loadtest/workflow.js`](loadtest/workflow.js), k6)

Two tenants share the engine, each with a one-step workflow that posts a 1p fee back to the ledger (a real call, with an idempotency key). A *noisy* tenant posts far more transfers than a *quiet* one; every transfer is a real ledger transfer. The quiet tenant's iterations poll until their instance completes (client-side e2e); at the end the script waits for the backlog to drain and prints the engine's own e2e percentiles per tenant from the histogram above.

```bash
docker run --rm -i -e HOST=host.docker.internal grafana/k6 run - <loadtest/workflow.js
# NOISY_RATE (default 40/s), QUIET_RATE (2/s), DURATION, ACCOUNTS, QUIET_P95_MS
```

What the runs showed, on a laptop (Docker Desktop, 4 CPUs shared by Kafka, two Postgres, two JVMs and k6), and what was changed because of it:

1. **The first version of the test measured the wrong thing.** Every transfer used the same two accounts, so they all queued on the ledger's row locks until its connection pool ran dry (51 s requests). Transfers now spread over 40 accounts, and the fee goes between the transaction's own accounts.
2. **Baseline at 10 + 2 transfers/s: the stack saturates.** The engine finished 4.5 instances/s; the noisy tenant's e2e p50 was 64 s, the quiet tenant's 9.6 s. **Fair claiming held**: the quiet tenant waited about 7× less than the noisy one with the same engine.
3. **The bottleneck was intake, not the engine.** The ledger's relay delivered in ~1 s (its poll interval), but the engine took a mean 17 s to consume: each event took ~225 ms on each of 3 consumer threads. Slow-query logging showed `COMMIT` dominating (~70 ms each, WAL fsync on Docker Desktop's disk).
   - Committing Kafka offsets per poll batch instead of per record (safe, because the inbox ignores redelivered events) cut that to 178 ms per event and the event lag to 9.6 s. **Kept.**
   - A bigger connection pool plus 6 consumers made it worse (371 ms per event): more contention on the same disk. **Not kept.**
4. **Claiming on demand instead of on a 500 ms tick** (`workflow.engine.wake-up`): the poller claims as soon as an event or a decision makes work due, and again whenever a worker frees up during a backlog. Three alternating runs at 4 + 1 transfers/s, each started only once the machine was idle (medians):

   | | wake-up off (default) | wake-up on |
   |---|---|---|
   | claim delay p50 | 440 ms | **56 ms** |
   | claim delay p95 | **885 ms** | 1,740 ms |
   | noisy e2e p50 (engine) | 1,402 ms | 1,333 ms |
   | quiet p95 (client) | **1.9 s** | 5.8 s |
   | claim queries | 1.9/s | 5–6/s |

   It reliably cuts the typical wait, but it runs about three times as many claim queries, most of which find one instance. On a database whose commits cost ~70 ms that load shows up in the tail, and one of the three runs fell behind entirely. The e2e median barely moved, because the ledger relay's 1 s poll is most of it. So it ships **off**; coalescing signals (claim at most every few tens of ms) is the obvious next step before turning it on.
5. **The test harness itself skewed early results:** the Compose Kafka healthcheck started a JVM every 5 s (about 1.5 cores under load; now once a minute after startup), and Kafka's data was not actually on its volume (`KAFKA_LOG_DIRS` was missing, so recreating the container lost every topic). Both are fixed in `docker-compose.yml`.

At a sustainable rate, a transfer's workflow finishes about 1.3 s after the ledger commits it: ~1 s waiting for the ledger's outbox relay, ~70 ms for the fee call, and the claim delay above.

### Tests (90, real Postgres and Kafka via Testcontainers; the ledger is a local stub server; the application connects as `workflow_app`, so row-level security applies throughout)

- **Conditions and validation:**
  - Every operator, missing and null fields.
  - Every-problem-at-once reporting with paths.
  - Cycles, unreachable steps, bounds, and `ledger.reverse` needing a transaction trigger.
- **API:**
  - Versioning, and tenant isolation (separate names, `404` across tenants).
  - Strict parsing (a misspelled field).
  - Stored versions can't be updated or deleted.
  - API keys, the admin token, and keys stored only as hashes.
- **Events from Kafka:**
  - A matching event starts instances only for tenants whose conditions hold.
  - The **same event delivered three times has one effect**.
  - Malformed records go to the dead-letter topic and later events still flow.
  - Instances keep their version; only the newest version fires.
  - A `labelling.item.disputed` event on the labelling platform's topic starts a review definition.
  - Keyset paging.
- **Execution** (`EngineIntegrationTest`, time moved by a test clock):
  - Approve finishes without touching the ledger; reject reverses **once, with a stable idempotency key**; no decision takes the timeout path.
  - A decision counts once (a second is `409`) and only in its own tenant; cancelling stops the instance and closes its task.
  - Ledger failures: exponential backoff reusing the same key until it succeeds, `Retry-After` honoured, giving up after 6 attempts, a refusal fails at once with the ledger's reason, an already-reversed transaction counts as done.
  - Branches on the payload, and a timer that fires only once its time has come.
- **Concurrency** (`EngineConcurrencyIntegrationTest`):
  - **8 engines race for 100 instances:** each runs exactly once, and no lease is left behind.
  - **A worker dies holding a lease:** nobody else runs the instance until the lease expires; then another worker finishes it (`RECOVERED` in its history), and every later write from the dead worker is refused.
- **Row-level security** (`TenancyIntegrationTest`), using deliberately careless SQL with no tenant filter:
  - A tenant scope sees only its own instances, approvals, definitions, tenant row, history and events.
  - It can't update another tenant's rows (0 rows) or insert into another tenant (a policy violation).
  - No scope sees nothing and writes nothing; the app role can't delete even as system; scope can't change inside a transaction.
- **Quotas and fairness** (`QuotaAndFairnessIntegrationTest`):
  - **8 engines claiming at once never lease more than a tenant's quota.** Repeated 10 times, because it caught a real snapshot race.
  - A noisy tenant with 30 due instances and a quiet one with 3 split a batch of 6 evenly.
  - The quota admin API.
- **Sagas** (`SagaIntegrationTest`):
  - Rejected → the hold is undone with its own key → `FAILED`. Steps are undone newest first.
  - A refused transfer has nothing to undo. Compensation retries until the ledger is back; a refused compensation is left for an operator.
  - Cancelling while waiting undoes the hold. **A cancel arriving mid-step waits for the step, so its transfer is undone too.**
  - Values come from the event; transfer and fail steps are validated.
- **Crash recovery** (`CrashRecoveryIntegrationTest`): the "process" dies (an `Error` nothing catches) at three points. In each case another worker takes over after the lease and the ledger posts each effect once:
  - after the ledger posted a transfer, before the checkpoint: the step reruns with the same key and the ledger replays it;
  - inside the checkpoint transaction: none of the step's update, compensation record or history line survives;
  - mid-compensation: each step is still undone exactly once.
- **Dead letters** (`DeadLetterIntegrationTest`, real Kafka):
  - A parked event is listed with its reason, then replayed and processed once.
  - A second replay is refused without `force`, and harmless with it.
  - A still-broken record is parked again; replay-all skips what was already replayed; the endpoints are operator-only.
- **Operators, metrics and search** (`OperatorAndMetricsIntegrationTest`):
  - A ledger `OPERATOR` token opens `/admin`; other roles get `403`; forged, expired, foreign-issuer and tenant-key bearers get `401`; a wrong `X-Admin-Token` isn't rescued by a valid token; an operator token isn't a tenant key.
  - `GET /api/v1/tenant` names the key's tenant; `?aggregateId=` finds a transaction's instances.
  - A finished workflow appears in `/actuator/prometheus` on the management port (started, finished, e2e buckets per tenant, claim and step timers), and neither metrics nor health are served on the public port.
  - Dead-letter replays record who replayed them.
- **The poller** (`PollerIntegrationTest`, with a one-hour tick so only signals can explain progress): an event that starts an instance wakes it; a backlog of 7 drains through 2 workers without ticks; without a backlog a finished worker does not poll.
- **Ledger side** (`KafkaOutboxIntegrationTest`, real Kafka):
  - The envelope, key and headers.
  - Events about one aggregate share a partition, in order.
  - With the broker down, the row stays unpublished and the batch stops.

## Data-labelling platform (`labelling/`)

People label text: one label per item (**classification**) or labelled spans in it (**spans**, for named entities, say). Every item is annotated independently by several labellers (the project's **overlap**), because the point of the platform is labels you can trust and measure. Week 1 hands out work so that every item gets exactly its overlap of independent annotations, however many people work at once. Week 2 measures the result: **gold questions** score each labeller, **Krippendorff's alpha** measures how far labellers agree beyond chance, and **majority vote** gives each item its answer. Week 3 goes further: **Dawid-Skene** learns how reliable each labeller is and weighs their votes accordingly. **Adaptive overlap** asks for more annotations only where labellers disagree. Items that never settle become **disputes**, sent to the workflow engine through Kafka. Week 4 **pays labellers through the ledger**, exactly once per annotation even when answers are lost, adds metrics and portal pages, and load-tests it all.

The service has its own Postgres (`labelling-db`, host port 5434) and runs on `:8095` (management `:8096`).

```bash
H='X-Admin-Token: dev-only-admin-token-change-me'   # or: Authorization: Bearer <ledger OPERATOR token>

# a project: the label schema is fixed at creation
curl -XPOST localhost:8095/admin/projects -H "$H" -H 'Content-Type: application/json' \
  -d '{"name": "ner", "kind": "SPANS", "labels": ["PER", "LOC"], "overlap": 3}'
# items, as JSON lines; importing the same file twice adds nothing
curl -XPOST localhost:8095/admin/projects/$PROJECT/items -H "$H" -H 'Content-Type: application/x-ndjson' \
  --data-binary @items.jsonl          # {"externalId": "s1", "text": "Ada Lovelace worked in London"}
# a labeller (the lb_ key is shown once)
curl -XPOST localhost:8095/admin/labellers -H "$H" -H 'Content-Type: application/json' -d '{"name": "ana"}'

# the labeller's loop
curl -XPOST localhost:8095/api/v1/projects/$PROJECT/tasks/next -H "Authorization: Bearer $KEY"   # 200 task, or 204: nothing left for you
curl -XPOST localhost:8095/api/v1/tasks/$ASSIGNMENT/annotation -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' \
  -d '{"leaseToken": "…", "annotation": {"spans": [{"start": 0, "end": 12, "label": "PER"}]}}'      # 201
curl -XPOST localhost:8095/api/v1/tasks/$ASSIGNMENT/release -H "Authorization: Bearer $KEY" \
  -H 'Content-Type: application/json' -d '{"leaseToken": "…"}'                                     # skip it: 204
```

### Projects, items and annotations

- **The schema is fixed** when the project is created (2–50 labels, overlap 1–10). Changing labels halfway would make earlier and later annotations incomparable; the app's database role can't update them at all.
- **Imports are all or nothing.** Every bad line is reported at once (`line 4: externalId 'ok1' appears earlier in the file`), and if any line is bad nothing is imported. A line whose `externalId` is already in the project with the same text is counted as `alreadyPresent`; with a different text it is an error, never a silent overwrite.
- **Annotations are validated strictly:** a label must be one of the project's; spans use UTF-16 offsets (what a browser's `Selection` gives), stay inside the text, are non-empty, may touch but not overlap, may not split an emoji in two, and number at most 200. Unknown fields are errors (a misspelled `lable` isn't ignored). Spans are stored sorted, so equal answers compare equal, which week 2's agreement statistics need.

### Handing out work: leases

Each (item, labeller) pair has at most one **assignment**: `LEASED` (theirs until the lease ends, 10 minutes by default), `SUBMITTED`, `RELEASED` (skipped: never offered to them again) or `EXPIRED`.

- **Oldest items first, and items in progress are passed over.** Candidates are locked with `FOR NO KEY UPDATE SKIP LOCKED`, and the free slots are counted again *after* the lock, in a fresh statement. Counting in the same statement would use a snapshot taken before the lock was granted, which is how two labellers could both see the last slot.
- **"Nothing left" is only said when it's true.** `SKIP LOCKED` can find nothing while items still have room, if they're all locked by other requests at that moment. The concurrency test caught this: labellers were told they were done with 3–11 of 120 annotations still missing. Now, when the quick attempt finds nothing, the service checks without locks whether anything is still eligible; if so it tries again in a new transaction that *waits* for the locks, oldest item first, so two waiting requests can't deadlock.
- **One live task per labeller per project.** Asking again (a reload, a second tab) returns the same task; concurrent requests from one labeller are serialised by a transaction-scoped advisory lock.
- **Expired leases.** A lease that runs out keeps its slot until someone else needs it: then it is marked `EXPIRED` and the slot is reused, and the late submission is refused (`409 lease-expired`). If nobody needed the slot, the late submission is accepted.
- **Fenced by token.** Retaking an expired task issues a new lease token; the old one stops working (`409 stale-lease`). Submitting the same answer again returns the stored annotation (a retry after a lost response is harmless); a different answer is `409 already-submitted`.

### Invariants in the database

These hold whatever the service does, checked by tests that bypass it with raw SQL:

| Rule | How |
|---|---|
| An item never gets more annotations than its overlap | `BEFORE INSERT` trigger on `annotations`: locks the item row, counts, raises `check_violation` |
| A labeller annotates an item once | `UNIQUE (item_id, labeller_id)` on assignments and annotations |
| Annotations never change | `BEFORE UPDATE OR DELETE` trigger, which applies to the table's owner too |
| The service can't delete or rewrite | it connects as `labelling_app`: no `DELETE` anywhere, no `UPDATE` of item text or project labels |
| Importing twice adds nothing | `UNIQUE (project_id, external_id)` |

### Gold questions

A gold question is an item imported with its correct answer: `{"externalId": "g1", "text": "…", "gold": {"label": "positive"}}`. The answer is validated against the project's schema like any annotation, and fixed: the service's role can't update it.

- **Mixed into everyone's work.** One task in every `goldEvery` (a project setting, default 10) is a gold question, starting with the first, so accuracy is measured from the start. Only while ordinary work remains: gold alone would score people who produce nothing.
- **Indistinguishable.** A gold task looks exactly like any other. Each labeller gets them in their own stable shuffled order, so "the first gold question is the one about the weather" can't be passed around. For the same reason labellers have **no endpoint showing their own accuracy**: watching a gold count tick up after a submission would reveal which task was gold.
- **Answered by everyone.** Gold items have no overlap limit (the overlap trigger lets them through; each labeller still answers once), never become `COMPLETE`, and are left out of agreement and results.

### Quality (operators)

```bash
curl localhost:8095/admin/projects/$PROJECT/agreement -H "$H"                  # Krippendorff's alpha
curl "localhost:8095/admin/projects/$PROJECT/agreement?metric=interval" -H "$H" # for numeric labels: 1-5 stars
curl localhost:8095/admin/projects/$PROJECT/labellers -H "$H"                  # gold accuracy, agreement with the majority
curl localhost:8095/admin/projects/$PROJECT/results -H "$H"                    # JSON Lines: every complete item, its votes and consensus
```

- **Krippendorff's alpha** ([`Krippendorff.java`](labelling/src/main/java/com/labelling/quality/Krippendorff.java)): 1 is perfect agreement, 0 is chance, negative is worse than chance. It's built from a coincidence matrix, one unit at a time, so it handles items with different numbers of annotations (partly done items, skipped tasks) as the method intends. It's checked against all four worked examples in Krippendorff's *Computing Krippendorff's Alpha-Reliability* (2011): 0.095, 0.692, 0.743 nominal and 0.849 interval. One test enters the four-coder example **through the HTTP API**, a skipped task standing for each missing judgement, and gets the paper's numbers back. Alpha is `null`, not 1, when every value is the same, since nothing could have disagreed.
- **Spans: character by character.** Each character is a unit, valued with the label covering it or "none", so 2 labellers marking `Ada Lovelace` and `Ada` partly agree. Characters between consecutive span boundaries all carry the same values, so each stretch is added once, weighted by its length. A randomised test checks this gives exactly the character-by-character answer.
- **Gold accuracy** with a 95% Wilson interval: 1 right of 1 is [0.21, 1], not "100%". Spans also get partial credit (F1 over exact spans), so finding 2 of 3 entities scores 0.8.
- **Agreement with the majority** per labeller: catches someone who disagrees with everyone, even before any gold is answered.
- **Majority vote** ([`Votes.java`](labelling/src/main/java/com/labelling/quality/Votes.java)): the most-voted label. A tie has no consensus (`"consensus": null, "tie": true`): picking one would be a coin toss presented as a fact. For spans, every span chosen by more than half the annotations. That is always a valid annotation: any two majorities share a labeller, whose spans can't overlap.
- **Results** stream as JSON Lines in `externalId` order, read 500 items at a time, so a large project is never held in memory.

### Dawid-Skene

```bash
curl localhost:8095/admin/projects/$PROJECT/dawid-skene -H "$H"   # priors, each labeller's estimated accuracy and confusion matrix
```

Majority vote counts every labeller the same. [`DawidSkene.java`](labelling/src/main/java/com/labelling/quality/DawidSkene.java) (Dawid and Skene, 1979) estimates every item's true label and every labeller's **confusion matrix** together, by expectation-maximisation. It learns that one labeller is right 85% of the time, another answers at random and a third calls everything "positive". Their votes are weighed accordingly, so two careless votes can lose to one careful one.

- It starts from the vote shares. **Gold questions are fixed to their known answer** and anchor the confusion matrices.
- A small pseudo-count keeps every probability above zero, so a labeller seen once isn't "never wrong". That makes it MAP EM, whose objective must never decrease, and a test checks that it doesn't.
- Classification only. Results add Dawid-Skene's answer and its probability to every line. The report counts the items where it overrules a clear majority, and the ties it settles.

**Tested on simulated labellers**, whose true confusion matrices and items' true classes are known. The simulated crowd is ten labellers, three per item, over 1,000 items: six careful (85% right), three answering at random, one leaning to one class.

| | Over five simulated worlds |
|---|---|
| Items right, Dawid-Skene | 0.88 to 0.90 |
| Items right, majority vote (ties broken by a coin) | 0.79 to 0.82 |
| Each labeller's estimated accuracy | within 0.1 of the truth (random answerers at 0.29–0.43 against 0.33) |
| Class priors | within 0.05 |

The tests assert Dawid-Skene beats majority vote by at least 4 points in every world, and that adding gold questions never makes it worse on a crowd where careful labellers are outnumbered. One test sets a tolerance from the sample size: the biased labeller's error rate on a class it sees about 90 times can only be estimated to within about ±0.05. A first, tighter assertion failed for exactly that reason.

### Adaptive overlap and disputes

```bash
curl -XPOST localhost:8095/admin/projects -H "$H" -H 'Content-Type: application/json' \
  -d '{"name": "sentiment", "kind": "CLASSIFICATION", "labels": ["pos", "neg"], "overlap": 3, "maxOverlap": 5, "minAgreement": 0.7}'
curl localhost:8095/admin/projects/$PROJECT/disputes -H "$H"
curl -XPOST localhost:8095/admin/projects/$PROJECT/items/$ITEM/resolution -H "$H" -H 'Content-Type: application/json' \
  -d '{"answer": {"label": "pos"}}'
```

Easy items don't need five opinions; hard ones need more than three.

- An item first needs `overlap` annotations. When it has them, the most popular answer needs `minAgreement` of the votes (and no tie).
- If it falls short, the item needs **one more**, goes back to being handed out, and is checked again, up to `maxOverlap`.
- Still short at `maxOverlap`, it is **disputed**. This is decided under the item's row lock, in the transaction that saves the last annotation. The same transaction writes a `labelling.item.disputed` event to an **outbox**.
- An operator records the final answer as the item's **resolution**. It is validated like an annotation, recorded once with who gave it, and appears in the results beside the vote.

The database holds the line here too. An item's requirement can only grow by one at a time and never past `maxOverlap`. Only a disputed item can be resolved, and only once. `minAgreement` must be above 0.5, or two answers could both "win".

Measured from the vote share at submission rather than from Dawid-Skene. The vote share is local to the item and deterministic, and needs no model refitted for the whole project inside a row lock. Dawid-Skene's view is in the results.

### Disputes to the workflow engine (Kafka)

The outbox relay publishes to `labelling.events` in **the ledger's envelope** (`eventId`, `eventType`, `aggregateType`, `aggregateId`, `occurredAt`, `payload`), keyed by item. It marks an event sent only after the broker's acknowledgement, and a failed event stops the batch so order holds. The workflow engine now consumes both topics, so a tenant can route disputes with an ordinary definition:

```json
{"name": "dispute-review",
 "trigger": {"event": "labelling.item.disputed", "when": [{"path": "/projectName", "op": "eq", "value": "sentiment"}]},
 "steps": [{"id": "review", "type": "approval", "on": {"approved": "done", "rejected": "done"}},
           {"id": "done", "type": "end"}]}
```

The payload carries the project, item, vote counts, agreement and a reason ("the most popular answer had 60% of 5 annotations; 70% was needed"). Delivery is at least once; the engine's inbox makes it effectively once. The engine needed no new code to handle these events, only the second topic in its listener.

### Who may do what

- **Operators** (`/admin/**`): the ledger's `OPERATOR` JWT (same secret and issuer as the ledger), or `X-Admin-Token`. Other roles get `403`; forged tokens `401`.
- **Labellers** (`/api/**`): their own `lb_` key, stored only as a SHA-256 hash. A labeller can't see or submit someone else's task (`404`), and a labeller key doesn't open `/admin`.

### Paying labellers through the ledger

```bash
# pay terms are part of the project: a rate per annotation, from a ledger account
curl -XPOST localhost:8095/admin/projects -H "$H" -H 'Content-Type: application/json' -d '{"name": "sentiment-paid",
  "kind": "CLASSIFICATION", "labels": ["pos", "neg"], "overlap": 3,
  "pay": {"perAnnotation": 25, "currency": "GBP", "fundingAccountId": "…", "minGoldAccuracy": 0.7}}'
curl -XPUT localhost:8095/admin/labellers/$LABELLER/ledger-account -H "$H" -H 'Content-Type: application/json' -d '{"accountId": "…"}'

curl -XPOST localhost:8095/admin/projects/$PROJECT/payouts -H "$H"   # pay all unpaid work: {"payouts": […], "skipped": […]}
curl localhost:8095/admin/projects/$PROJECT/payouts -H "$H"
curl -XPOST localhost:8095/admin/payouts/$PAYOUT/retry -H "$H"      # a FAILED payout, after topping up the funding account
curl localhost:8095/api/v1/payouts -H "Authorization: Bearer $KEY"  # a labeller's own
```

A **payout run** pays each labeller for their annotations that no payout covers yet: one ledger transfer per labeller, from the project's funding account to theirs, at the project's rate. Gold answers count: they are work too.

**Paid exactly once, even when the network lies.** A run has two steps, and no database transaction is ever held open around an HTTP call:

1. **Create** (one transaction, one run per project at a time): each labeller's unpaid annotations become a `PENDING` payout that lists them.
2. **Send**: each pending payout is posted to the ledger with **the payout's id as the `Idempotency-Key`**, then marked `PAID` with the ledger's transaction id. If the ledger refuses (an overdrawn funding account, say), it is marked `FAILED` with the ledger's reason.

If the ledger posts the transfer but its answer is lost (a timeout, a crash before `PAID` is saved), the payout stays `PENDING`. It is sent again, on the next run or by a background job every minute, with the same key. The ledger then replays its first transaction instead of posting a second. `Retry` on a failed payout uses the same key too: the ledger rolls back a refused key's claim, so the retry can succeed once the account is funded.

**The database keeps payouts honest** ([`V4__payouts.sql`](labelling/src/main/resources/db/migration/V4__payouts.sql)), whatever the service does:

| Rule | How |
|---|---|
| An annotation is in at most one payout | `payout_annotations.annotation_id` is the primary key |
| A payout lists exactly its count of annotations, all the labeller's, all in the project | deferred constraint triggers on both tables, checked once per payout per transaction at commit |
| The amount is the count times the rate | `CHECK (amount = annotations * per_annotation)` |
| `PAID` exactly when there is a ledger transaction | `CHECK ((status = 'PAID') = (ledger_transaction_id IS NOT NULL))` |
| A paid payout never changes | `BEFORE UPDATE OR DELETE` trigger |
| Pay terms are all set or all unset | `CHECK` on the project's four columns; the service's role can't change them later |

**Who isn't paid, and why**, is part of every run's answer:

- A labeller with **no ledger account** yet is skipped; their work waits, unpaid, for the next run.
- With `minGoldAccuracy` set, a labeller is **held** when the top of their 95% Wilson interval on gold questions is below it: they are paid only once the evidence no longer says they're below the bar. "1 of 1 right" isn't evidence either way; "3 of 12 right" (at most 53%) is evidence of a problem. The reason is spelled out: `held: 3 of 12 gold questions right; with 95% confidence at most 53%, below the project's 70%`.

### Metrics (Prometheus on the management port)

```bash
curl -s localhost:8096/actuator/prometheus | grep ^labelling_
```

| Metric | What it shows |
|---|---|
| `labelling_tasks_next_seconds` (histogram; `project`, `outcome` = task/none) | how long it takes to hand out work, under contention |
| `labelling_annotations_submitted_total` (`project`, `gold`) | throughput, and the share of gold |
| `labelling_items_settled_total` (`outcome` = complete/extended/disputed) | how often items need more labellers, or a human |
| `labelling_leases_expired_total` | work started and abandoned |
| `labelling_outbox_unpublished`, `labelling_outbox_oldest_age_seconds` | disputes stuck on the way to Kafka (alert on the age) |
| `labelling_payouts_total` (`outcome` = paid/failed/unavailable/held), `labelling_payouts_amount_total` (`currency`) | money moved, and why it didn't |

Counters are recorded after the transaction commits, so a rolled-back submission counts nothing.

### Portal pages

Three pages in the audit portal, under **Labelling** (nginx sends `/lb/` to the service):

- **Projects** (operators): projects with their pay terms; a form to create one, with adaptive overlap and pay; labellers, each key shown once, and the ledger account each is paid into.
- **A project** (operators): live counts; JSON Lines import, checked line by line in the browser before sending; Krippendorff's alpha read against Krippendorff's thresholds (reliable from 0.8, tentative from 0.667); each labeller's gold accuracy **with its Wilson interval** and a `pay held` badge; Dawid-Skene's estimates and confusion matrices; disputes, resolved with one click (or by choosing spans); payouts with run and retry, each linked to its ledger transaction; results download.
- **Label** (labellers, with their own `lb_` key, kept in the browser tab only): pick a project and work. Classification by button or number key. Spans by selecting text: selections are trimmed of surrounding spaces and checked as the server checks them (UTF-16 offsets, no overlaps, no split emoji), so the server rarely has to refuse one. Skip, and see your payouts.

### Load test ([`loadtest/labelling.js`](loadtest/labelling.js), k6)

```bash
docker compose up -d --build
docker run --rm -i --network java-project_default -e LABELLING_URL=http://labelling:8095 -e LEDGER_URL=http://app:8080 \
  grafana/k6 run - <loadtest/labelling.js
# LABELLERS (default 60), THINK_MS (2000; 0 = as fast as possible), ITEMS (2000), GOLD (50), DURATION (90s)
```

Each virtual user is a labeller: lease the next task, read it for 1–3 s, answer, repeat. The project has overlap 3, adaptive up to 5 below 70% agreement, and gold every 10 items. Each item's text names its true label. Most labellers are right 90% of the time and every fifth 60%, so items really are extended and disputed. Everyone contends for the same oldest open items.

After the load, the test **checks**, not just measures:

- every finished item has 3–5 annotations from different labellers;
- once no item is open, the results file accounts for every annotation the stats count;
- then it runs payouts against the real ledger. Every labeller is paid, the total equals annotations × rate, the ledger's balances agree to the penny, and a second run pays nothing.

Results on a 4-core laptop running the whole stack in Docker Desktop (Windows), k6 inside the Compose network:

| | Latency (p50 / p95 / p99) | Rate |
|---|---|---|
| 60 labellers, 1–3 s per item: `next task` | 23–55 ms / 145–294 ms / 0.29–0.51 s | 23–26 tasks/s |
| the same: `submit` | 17–45 ms / 112–244 ms / 0.18–0.36 s | |
| As fast as possible (`THINK_MS=0`, 50 labellers) | | **42–44 tasks/s** once the JVM is warm, all 4 cores busy |

Over 16 runs, no request failed, and every correctness and payout check passed every time. The rows above are the four clean runs of the default scenario. **Three runs had stalls of 6–15 s**, and the load test caught where they came from: a `COMMIT` waiting several seconds on a single WAL `fsync` (`IO:WALSync`), with every other commit queued behind it and lease requests queued behind those commits' row locks. It's Docker Desktop's virtual disk. GC pauses stayed under 25 ms. A real database disk doesn't do this; turning off `synchronous_commit` would hide it, at the price of the durability that annotations and payouts rely on.

**What the load test found and fixed.** The first runs managed 23 tasks/s with p95 over 2 s. A sampled `pg_stat_activity` and `EXPLAIN ANALYZE` showed the database spending its CPU on one line. Leasing a task excludes the items the labeller has already done or skipped, and no index covered that (`status IN ('SUBMITTED', 'RELEASED')`). So every request read **the whole `assignments` table, every project's**, two or three times. The cost grew with the platform's entire history, not with the project. [`V5`](labelling/src/main/resources/db/migration/V5__finished_assignments_index.sql) adds a partial index on the labeller's finished work in the project, and the query names the project. That query went from 11 ms to under 2 ms at 11,000 assignments, and stays there as history grows; the database's CPU under saturation dropped from 220% to 150%. Two theories were tested and ruled out on the way, each with a measurement:

- Locking 1 candidate row per request instead of 10: throughput barely changed.
- A connection pool of 30 instead of 10: unchanged, because the pool was only where the queue formed.

### Tests (90, real Postgres and Kafka via Testcontainers; the service connects as `labelling_app`)

- **Validation** (`AnnotationValidatorTest`): labels, unknown fields, sorting, empty spans, bounds, overlap and touching, surrogate pairs, every problem reported at once, the span limit.
- **Projects and imports** (`ProjectApiIntegrationTest`): operator and labeller auth, keys stored as hashes, schema validation, idempotent imports, an import with any bad line imports nothing and lists every problem, the app role can't delete or rewrite.
- **A task's life** (`TaskIntegrationTest`, time moved by a test clock): completion at the overlap, asking again, the last slot, skipping, expiry and the refused late submission, the accepted late submission, new tokens on retake, idempotent resubmission, invalid annotations keep the lease, others' tasks, oldest first, spans; and the database refusing an extra annotation and any change to one.
- **Concurrency** (`TaskConcurrencyIntegrationTest`):
  - **12 labellers race through 40 items with overlap 3, over HTTP:** exactly 120 annotations, 3 different labellers per item, every item `COMPLETE`, no lease left behind. Repeated 3 times; it caught the premature "nothing left".
  - One labeller asking 8 times at once holds one lease.
- **Alpha** (`KrippendorffTest`): the paper's four worked examples, undefined when nothing varies, a weighted unit equals that many copies, coder order doesn't matter.
- **The rest of the maths** (`QualityMathTest`): span segments equal character-by-character alpha on 200 random cases, majority and ties, the majority-of-spans rule, partial credit on gold, Wilson intervals.
- **Gold** (`GoldIntegrationTest`): answers validated at import and unchangeable on re-import or by the service's role; the exact sequence `g n n g n n n n` for one in three; a task never mentions gold; everyone answers a gold item whatever the overlap; no gold once real work runs out.
- **Dawid-Skene** (`DawidSkeneTest`, simulated crowds; `DawidSkeneIntegrationTest`): beats majority vote and recovers each labeller over five worlds, the objective never decreases, gold stays fixed and helps, unanimous labellers give the unanimous answer; through the API, a labeller who always says "pos" is estimated at 50% with "neg → pos" at 1, and every item's answer is right with probability > 0.99.
- **Adaptive overlap** (`AdaptiveOverlapIntegrationTest`): unanimous items are done at their overlap; 2 of 3 gets a fourth; a tie and then 3 of 5 is disputed with exactly one event and its payload; resolution with a ledger operator's name, once, validated, only for disputes; settings validated; the database refusing a jump of two, a decrease, a resolution of an undisputed item and a second resolution.
- **Under the race** (`TaskConcurrencyIntegrationTest`, repeated 3 times): 12 labellers with split opinions and adaptive overlap. Every item ends complete and unanimous, or disputed at exactly 4 annotations with exactly one event, and never has more annotations than it needs.
- **The outbox** (`OutboxRelayIntegrationTest`, `KafkaOutboxIntegrationTest`): a failed event stops the batch and is sent first next time; a dispute reaches a real broker in the ledger's envelope, keyed by item, marked sent after the acknowledgement.
- **Quality through the API** (`QualityIntegrationTest`): the published example entered by four labellers; three labellers with planned answers giving known accuracy, Wilson bounds, agreement with the majority, alpha and results; span agreement; operator-only endpoints and a 404 that is problem JSON, not half a stream.
- **Payouts** (`PayoutIntegrationTest`, against a stub ledger that replays by idempotency key and can be scripted to refuse, or to post and then lose its answer):
  - each labeller paid once per annotation, and a later run pays only new work;
  - a labeller without a ledger account waits, then is paid;
  - a labeller confidently below the gold bar is held, with the reason;
  - a payout whose answer was lost stays pending and is paid exactly once when sent again;
  - a refused payout fails with the ledger's reason and succeeds on retry with the same key;
  - **concurrent runs pay every annotation exactly once**;
  - pay terms are validated;
  - the database refuses a second payout for an annotation, someone else's annotation, a mismatched count, a wrong amount and any change to a paid payout; the service's role can't change an amount or take an annotation off a payout.
- **Metrics** (`MetricsIntegrationTest`): submissions, settlements and lease timings appear in Prometheus format on the management port, and not on the public one.

## Tests

```bash
cd backend && ./gradlew build     # needs Docker running (Testcontainers)
cd gateway && ./gradlew build     # Redis via Testcontainers
cd workflow && ./gradlew build    # Postgres and Kafka via Testcontainers
cd labelling && ./gradlew build   # Postgres via Testcontainers
cd frontend && npm test           # money, API error, session, rate-limit header, workflow and labelling client, span selection unit tests
```

## Invariants and where they're enforced

| Invariant | Application | Database |
|---|---|---|
| Money is integer minor units, never floating point | `Money`, `long` everywhere | `BIGINT` columns |
| Entry amounts are positive | `Posting` validation | `CHECK (amount_minor_units > 0)` |
| Each transaction balances (Σ debits = Σ credits) and has ≥ 2 entries | `Posting` validation | Deferred constraint triggers, checked at `COMMIT` |
| Entry currency = account currency = transaction currency | `JournalService` | Composite FKs `(account_id, currency)`, `(transaction_id, currency)` |
| Ledger entries are append-only | `@Immutable` entity | Trigger rejects `UPDATE` / `DELETE` / `TRUNCATE` |
| Journal transactions only change `POSTED → REVERSED` | No update paths | Guard trigger |
| No negative balance unless the account allows it | `Account.applyNetEffect` | `CHECK (allow_negative OR balance >= 0)` |
| Cached balance = Σ signed entries | Updated in the same DB transaction as the entries | Verified by `LedgerAuditQueries` in tests |
| No deadlocks between concurrent postings | Accounts locked with `SELECT … ORDER BY id FOR UPDATE` | — |
| A transaction is reversed at most once, and a reversal can't itself be reversed | Original row locked, then status checked | `UNIQUE (reverses_transaction_id)` |
| A retried request is applied at most once | `IdempotencyService` | `PRIMARY KEY (client_id, idempotency_key)` |

### Concurrency tests (`ConcurrencyIntegrationTest`, real Postgres)

- **50 parallel transfers from an account holding 30 transfers' worth:** exactly 30 succeed and 20 are refused. No lost updates, no negative balance.
- **50 opposing transfers (A→B and B→A) released at the same moment:** all succeed, with no deadlock.
- **Control:** locking the same two rows in opposite orders *does* deadlock, and Postgres reports `deadlock detected`. This shows the test above is meaningful.
- **20 concurrent retries with one idempotency key:** exactly one posting.
- **10 concurrent reversals of one transaction:** exactly one succeeds; the rest get `409`.

**Sign convention:** ASSET and EXPENSE accounts are debit-normal; LIABILITY, EQUITY and REVENUE are credit-normal. Balances are stored in the account's normal sign, so a customer's deposit (a LIABILITY to us) shows as a positive balance.

## Roadmap

- [x] **Week 1:** schema, invariants in the database, core posting engine, CI, OpenAPI
- [x] **Week 2:** `Idempotency-Key` handling, concurrency tests (50 threads, A↔B deadlock test), reversals
- [x] **Week 3:** CSV / webhook settlement import, matching engine, discrepancy API, roles + JWT, keyset pagination, outbox events
- [x] **Week 4:** React + TypeScript audit portal with a generated client, nginx container, CI for both halves

### Workflow engine

- [x] **Week 1:** Kafka (KRaft) in Compose; the ledger's outbox relay publishes to `ledger.events` (ack before marking published, keyed by aggregate); a workflow service with its own Postgres; tenants with API keys; versioned, strictly validated JSON definitions; exactly-once instance creation from at-least-once delivery (inbox plus unique constraint); a dead-letter topic
- [x] **Week 2:** the execution engine: durable steps claimed with `SKIP LOCKED`, leases fenced by token, approvals, timers, branches, retries with backoff, calling the ledger (reversal with an idempotency key), instance history and cancel
- [x] **Week 3:** Postgres row-level security per tenant (a non-owner app role, fail-closed scopes), exact per-tenant concurrency quotas and round-robin fair claiming, sagas (`ledger.transfer` undone newest first on failure or cancel, cancel-at-checkpoint), dead-letter listing and replay, crash-recovery tests
- [x] **Week 4:** Prometheus metrics (per-tenant e2e, event lag and claim delay histograms, backlog gauges), operators signing in with the ledger's JWT (`OPERATOR` role, replays audited by name), portal pages (instances, live timeline with cancel, approval inbox, tenants and quotas, dead-letter replay), a k6 load test with noisy and quiet tenants, batch offset commits, an optional wake-up poller measured and left off

### Gateway

- [x] **Week 1:** Spring Cloud Gateway in front of the ledger, a multi-bucket Redis token bucket (atomic Lua, Redis clock), `429` with `Retry-After` and `RateLimit-*`, fail-open or fail-closed, a two-instance test, Compose and CI
- [x] **Week 2:** sliding-window limiter (mixed with token buckets in one atomic script), per-route policies (login quota, money, bulk), role-specific limits from JWTs verified at the edge, a global cap, runtime overrides spread by Redis pub/sub
- [x] **Week 3:** a circuit breaker (after rate limiting, counting only real outages) with per-route timeouts and explained fallbacks, GET retry on connection failure, invalid tokens refused at the edge, end-to-end request IDs (gateway, ledger logs, problem bodies, portal), structured access log
- [x] **Week 4:** Prometheus metrics (decisions per policy, Redis check and per-route latency histograms, breaker state, fallbacks by reason), a live rate-limit page in the portal, a k6 load test with pass/fail thresholds

### Data-labelling platform

- [x] **Week 1:** a service with its own Postgres; labellers with API keys and operators with the ledger's JWT; projects with a fixed label schema (classification or spans); all-or-nothing JSONL import; leased tasks (`SKIP LOCKED`, recount after the lock, waiting fallback, token fencing, expiry); strictly validated annotations; overlap, one-per-labeller and immutability enforced in the database; Compose and CI
- [x] **Week 2:** gold questions (validated, fixed, mixed in one in `goldEvery`, indistinguishable, shuffled per labeller), accuracy with Wilson intervals and span partial credit, Krippendorff's alpha (nominal and interval; spans by character) tested against the published worked examples, majority vote with honest ties, JSON Lines results
- [x] **Week 3:** Dawid-Skene (MAP EM, gold fixed) tested on simulated crowds against the truth, adaptive overlap with bounds the database enforces, disputes and resolutions, an outbox relaying `labelling.item.disputed` to Kafka in the ledger's envelope, and the workflow engine consuming it
- [x] **Week 4:** paying labellers through ledger transfers (the payout id as the idempotency key, invariants in the database, quality holds from Wilson intervals), Prometheus metrics, portal pages (projects, quality, disputes, payouts, a labelling screen with span selection), a k6 load test that checks correctness and the money, and the missing index it found
