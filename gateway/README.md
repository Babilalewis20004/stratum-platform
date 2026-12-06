# API gateway and distributed rate limiter (`gateway/`)

> Part of **[Stratum](../README.md)**. Run the whole stack with the [root quickstart](../README.md#quickstart).

Spring Cloud Gateway (reactive, Netty) in front of the ledger. Rate limiting uses its own **token buckets and sliding windows in Redis**, so every gateway instance enforces one shared limit.

```bash
curl -i -u auditor:auditor localhost:8000/api/v1/accounts
# Gateway-RateLimit-Policy: default   RateLimit-Limit: 30   RateLimit-Remaining: 29   RateLimit-Reset: 1
```

Over the limit, the gateway answers **`429`** itself and the ledger never sees the request. The response carries `Retry-After`, the `RateLimit-*` headers and the same RFC 9457 problem JSON the ledger uses. API docs aren't limited, and paths outside the routes are `404` without being proxied.

## Policies per route

Each route picks a policy, and a request must pass **every** limit in it that applies to the caller ([`application.yml`](src/main/resources/application.yml)):

| Policy | Routes | Limits | Why |
|---|---|---|---|
| `auth` | `POST /auth/token` | sliding window: 20/min per IP, 5/min per credential | Each attempt costs the ledger a bcrypt check. Password guessing needs a strict quota |
| `money` | `POST /transfers`, `POST /transactions/*/reversals` | per IP 60 (10/s); per client 10 (2/s) **and** 300/min; **global** 200 (100/s) | Postings lock account rows. The global cap protects total posting throughput |
| `bulk` | `POST /settlements/imports`, `POST /reconciliation/runs` | per client 6/min, global 30/min | These scan whole tables |
| `default` | everything else under `/api` | per IP 120 (20/s); per client 30 (5/s), **auditors 60 (10/s)** | Auditors page through history in bulk |

**The two algorithms:**

- **Token bucket:** a burst up to *capacity*, then a sustained *refill* rate. Good for smoothing ordinary traffic.
- **Sliding-window log:** at most *N* in **any** window, stored as one sorted-set entry per request. It has no boundary burst: a fixed window lets a client fit 2N requests into a short span by straddling the reset, and the tests show a sliding window doesn't. Memory is O(N) per key, so capacity is capped at 10,000, and above that a token bucket is the right tool.

## Who the caller is

- **Bearer tokens are verified at the edge**, using the ledger's HS256 secret and issuer. A valid token buckets the caller by its **subject**, so logging in again for a fresh token doesn't reset anyone's allowance. Its `roles` select role-specific limits.
- **An invalid Bearer token (forged, expired, wrong issuer, malformed) is refused at the edge with `401`** before rate limiting, so it costs one HMAC check and no Redis or ledger work. The response matches the ledger's own 401 (`WWW-Authenticate: Bearer`, the same problem type), so the portal handles both the same way and signs the user out.
- **HTTP Basic** is forwarded, since only the ledger can check passwords. Until then it is the pseudo-role `UNVERIFIED`, bucketed by a **hash of the `Authorization` header**, never by the name in it:
  - `Basic operator:wrong` can't drain the real operator's bucket.
  - Inventing new credentials does get a fresh per-client bucket, which is why every policy also has a per-IP limit.
- **`X-Forwarded-For` is trusted only as far as configured** (`TRUSTED_PROXIES`, 1 behind the portal's nginx). The gateway reads the entry appended by the outermost trusted proxy; anything further left is client-supplied and ignored. The gateway must therefore only be reachable through that proxy (port 8000 is published for local use only).

## How the limiter works ([`rate_limit.lua`](src/main/resources/scripts/rate_limit.lua))

- **One atomic Lua call per request, covering every limit.** It refills or trims each limit, checks it, and charges it. With no read-then-write gap, concurrent requests on any number of instances can't both take the last slot.
- **All-or-nothing.** Every limit is charged only if *every* limit has room. A request refused by the per-client window costs nothing in the per-IP bucket.
- **Redis's clock (`TIME`), never the gateway's.** Instances with skewed clocks still agree.
- **Unique window entries.** Entries are named `<µs timestamp>-<position>`, so hundreds of requests in the same microsecond can't collapse into one entry and undercount.
- **No timers, bounded memory.** Buckets are computed lazily from the elapsed time, and every key expires as soon as it would be empty or full again.
- **If Redis is down or slower than 250 ms:** `fail-open: true` (default) passes traffic through unlimited and logs it, favouring availability. `fail-open: false` answers `503`, favouring protection. The gateway starts either way.

## Changing limits at runtime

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

## When the ledger is slow or failing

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

## Request IDs and access logs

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

## Metrics (Prometheus on the management port)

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

## Load test ([`loadtest/ratelimit.js`](../loadtest/ratelimit.js), k6)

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

## Tests (75, real Redis via Testcontainers)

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

## Roadmap

- [x] **Week 1:** Spring Cloud Gateway in front of the ledger, a multi-bucket Redis token bucket (atomic Lua, Redis clock), `429` with `Retry-After` and `RateLimit-*`, fail-open or fail-closed, a two-instance test, Compose and CI
- [x] **Week 2:** sliding-window limiter (mixed with token buckets in one atomic script), per-route policies (login quota, money, bulk), role-specific limits from JWTs verified at the edge, a global cap, runtime overrides spread by Redis pub/sub
- [x] **Week 3:** a circuit breaker (after rate limiting, counting only real outages) with per-route timeouts and explained fallbacks, GET retry on connection failure, invalid tokens refused at the edge, end-to-end request IDs (gateway, ledger logs, problem bodies, portal), structured access log
- [x] **Week 4:** Prometheus metrics (decisions per policy, Redis check and per-route latency histograms, breaker state, fallbacks by reason), a live rate-limit page in the portal, a k6 load test with pass/fail thresholds
