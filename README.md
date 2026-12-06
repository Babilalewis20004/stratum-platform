# Stratum

**A double-entry ledger, and three services that rely on it for money: an edge rate limiter, an event-driven workflow engine, and a data-labelling platform that pays its labellers through the ledger. Correctness is enforced in PostgreSQL, not just promised by the code.**

[![CI](https://github.com/Babilalewis20004/stratum-platform/actions/workflows/ci.yml/badge.svg)](https://github.com/Babilalewis20004/stratum-platform/actions/workflows/ci.yml)

> **Live demo:** `[Live Demo Link]`. Not deployed yet; the whole stack runs locally with one command ([Quickstart](#quickstart)).

> **`[Hero Screenshot / Demo GIF]`**. Capture, in this order (about 20 s at 1280×800):
> 1. **Transfer simulator → "5× in parallel"**: five identical requests, one posting, four `Idempotent-Replayed: true`.
> 2. **Rate limits**: the burst chart draining to `429`s and refilling.
> 3. **Labelling → Label**: selecting spans in a sentence and submitting.
> 4. **Labelling → Project → Payouts**: a `Paid` row, clicked through to its balanced ledger transaction.

---

## The problem

Systems that move money rarely fail on the happy path. They fail at the edges: a client retries after a timeout, a message is delivered twice, two requests race for the last unit of something, a response is lost after the work was done. Fixes added in application code alone eventually miss a path.

## The solution

Each service here treats those edges as the main requirement, in three ways:

- **The database enforces the rules.** Debits equal credits, entries are append-only, an annotation is paid at most once. These are constraints and triggers, so they hold even against a bug or raw SQL.
- **Every retry is safe.** Idempotency keys, a transactional outbox, inboxes and leases fenced by tokens turn at-least-once delivery into effects that happen exactly once.
- **Tests try to break it.** 50-thread races, deliberately lost responses, crashed workers and k6 load tests check the invariants afterwards, not just the status codes.

## Key features

**Ledger** ([`backend/`](backend/README.md))
- Double-entry postings in integer minor units. **Zero-sum and append-only are enforced by Postgres** (deferred constraint triggers checked at `COMMIT`, composite currency foreign keys).
- **`Idempotency-Key`** on every money-moving POST. A retry replays the original response byte for byte; a concurrent duplicate waits on the unique index, then replays.
- **Bank reconciliation**: CSV import and HMAC-signed webhooks, a two-pass matching engine, a discrepancy queue with optimistic locking and an audit trail.
- **Transactional outbox** to Kafka (`ledger.events`), ordered per aggregate and marked sent only after the broker's acknowledgement.

**Gateway** ([`gateway/`](gateway/README.md))
- **Distributed rate limiting**: token buckets and sliding windows in one atomic Redis Lua script, timed by Redis's clock and shared by every gateway instance.
- Per-route and per-role policies from JWTs verified at the edge. Runtime overrides spread over Redis pub/sub.
- A circuit breaker that counts only real outages, explained fallbacks, and request IDs end to end.

**Workflow engine** ([`workflow/`](workflow/README.md))
- Tenants define workflows in JSON (approvals, timers, branches, ledger transfers). Events from Kafka start them **exactly once**: an inbox and a unique constraint absorb redelivery.
- Durable steps claimed with `SKIP LOCKED` and fenced leases. **Sagas** undo completed ledger transfers when a workflow fails or is cancelled.
- **Row-level security per tenant**, fail-closed. Exact per-tenant concurrency quotas, with fair round-robin claiming.

**Data-labelling platform** ([`labelling/`](labelling/README.md))
- Leased tasks: every item gets exactly its overlap of independent annotations, however many labellers race. Overlap and immutability are enforced by triggers.
- **Label quality you can measure**: gold questions with Wilson intervals, **Krippendorff's alpha checked against the published worked examples**, **Dawid-Skene** EM tested on simulated crowds. Adaptive overlap where labellers disagree.
- Disputes go to the workflow engine over Kafka. **Labellers are paid through ledger transfers exactly once**, even when the ledger's answer is lost.

**Portal** ([`frontend/`](frontend/README.md)): React and TypeScript pages for every service. The client is typed from the ledger's OpenAPI spec, and CI fails if the two drift apart.

## Tech stack and rationale

| Layer | Choice | Why it fits |
|---|---|---|
| Services | **Java 21, Spring Boot 4.2** | One stack across four services. Records, sealed interfaces and pattern-matching `switch` keep the domain code small (e.g. a ledger call's result is `Posted`, `Refused` or `Unavailable`) |
| Database | **PostgreSQL 16** (Flyway) | The guarantees live here: CHECKs, deferred constraint triggers, `SKIP LOCKED`, advisory locks, row-level security, partial indexes |
| Messaging | **Apache Kafka 4.4** (KRaft) | Ordered per key, replayable, consumer groups; fed by transactional outboxes. KRaft means no ZooKeeper to run |
| Rate limiting | **Spring Cloud Gateway 2026.0**, **Redis 7** | Reactive edge proxy; one Lua script makes each limit check atomic across gateway instances |
| Resilience | **Resilience4j** | A circuit breaker and timeouts per route, with metrics |
| Portal | **React 19, TypeScript 6, Vite 8, TanStack Query, openapi-typescript** | Types generated from the ledger's OpenAPI spec make a missing `Idempotency-Key` a compile error; server state is cached and polled declaratively |
| Edge | **nginx** | Serves the portal and proxies `/api`, `/wf` and `/lb` from the same origin, so no service needs CORS |
| Observability | **Micrometer, Prometheus** | Latency histograms, backlog gauges and money counters on separate management ports |
| Testing | **JUnit 5, Testcontainers, Vitest, k6** | Real Postgres, Kafka and Redis in tests. Load tests assert invariants and balances, not only latency |
| Delivery | **Docker Compose, GitHub Actions** | One command runs 10 containers. CI builds and tests each module, plus OpenAPI drift checks |

## System architecture

```mermaid
flowchart LR
    user([Browser]) --> web["web · nginx :3000<br/>React portal"]
    client([API client]) --> gw

    web -- "/api" --> gw["gateway :8000<br/>rate limits · JWT · breaker"]
    gw <--> redis[(Redis)]
    gw --> ledger["ledger :8080<br/>postings · idempotency · reconciliation"]
    ledger <--> pg[(Postgres<br/>ledger)]

    web -- "/wf" --> wf["workflow :8090<br/>tenants · steps · sagas"]
    wf <--> wfdb[(Postgres<br/>workflow, RLS)]

    web -- "/lb" --> lb["labelling :8095<br/>tasks · quality · payouts"]
    lb <--> lbdb[(Postgres<br/>labelling)]

    ledger -- "outbox: ledger.events" --> kafka{{Kafka}}
    lb -- "outbox: labelling.events" --> kafka
    kafka -- "consume (inbox, exactly-once start)" --> wf

    wf -- "transfers / reversals<br/>Idempotency-Key" --> ledger
    lb -- "payouts<br/>Idempotency-Key = payout id" --> ledger
```

- **One identity.** The ledger issues JWTs; the gateway, the workflow engine and the labelling platform verify the same token, so operators sign in once. Tenants and labellers use their own API keys, stored only as hashes.
- **Every service owns its database.** They share nothing but events on Kafka and calls to the ledger's API, each with an idempotency key.

| Service | Port | Management (health, Prometheus) | Database |
|---|---|---|---|
| Portal (nginx) | 3000 | | |
| Gateway | 8000 | 8001 | Redis 6379 |
| Ledger | 8080 | | Postgres 5432 |
| Workflow engine | 8090 | 8091 | Postgres 5433 |
| Labelling | 8095 | 8096 | Postgres 5434 |
| Kafka (host listener) | 9094 | | |

## Engineering decisions and trade-offs

**1. Invariants live in the database, not only in the service.**
The service checks the rules for good error messages, and Postgres enforces them for correctness:
- a transaction's balance is checked by deferred constraint triggers at `COMMIT`;
- ledger entries and annotations can't be updated or deleted;
- a payout's amount must equal its count times its rate;
- the workflow and labelling services connect as roles that can't `DELETE` at all.

Tests bypass the service with raw SQL to prove each rule holds. *Cost:* more logic in SQL migrations, which are harder to refactor than Java. Errors raised at commit time surface as `TransactionSystemException` and need unwrapping. ([ledger invariants](backend/README.md#invariants-and-where-theyre-enforced), [payout invariants](labelling/README.md#paying-labellers-through-the-ledger))

**2. Exactly-once effects, built from at-least-once delivery.**
No database transaction is ever held open around a network call. Instead:
- state changes write to an outbox in the same transaction;
- a relay publishes and marks rows sent only after the broker acknowledges;
- consumers de-duplicate through an inbox and a unique constraint.

Calls to the ledger carry deterministic idempotency keys. A labelling payout is created first and sent second, using the payout's own id as the key, so a lost response is simply sent again, and the ledger replays its first answer instead of paying twice. *Cost:* up to a second of relay latency, and more states to reason about (`PENDING`, retry jobs). ([workflow](workflow/README.md#exactly-once-effects-from-at-least-once-delivery), [payouts](labelling/README.md#paying-labellers-through-the-ledger))

**3. Measure, then change one thing.**
Each load test ships with the findings it produced, including the changes that were *rejected*:
- **Labelling:** a sampled `pg_stat_activity` and `EXPLAIN ANALYZE` found a task-leasing query reading every assignment ever made. A partial index took it from 11 ms to under 2 ms, and it no longer grows with history. Two plausible theories (lock batching, pool size) were measured and ruled out. Tail stalls were traced to WAL `fsync` on Docker Desktop's disk, not to the code.
- **Workflow:** a wake-up poller cut the median claim delay from 440 ms to 56 ms but doubled p95, so it ships off.

*Cost:* slower progress than tuning by intuition, and every number is labelled as coming from a laptop. ([labelling load test](labelling/README.md#load-test-loadtestlabellingjs-k6), [workflow load test](workflow/README.md#load-test-loadtestworkflowjs-k6))

## Quickstart

**Prerequisites:** Docker Desktop (or Docker Engine with Compose v2). The idle stack uses about 3 GB of memory, a third of it Kafka. To run the tests: JDK 21 and Node.js 24 (the versions CI uses).

```bash
git clone https://github.com/Babilalewis20004/stratum-platform.git
cd stratum-platform
cp .env.example .env                 # optional: without it, Compose uses dev-only defaults
docker compose up -d --build         # Postgres x3, Redis, Kafka, ledger, gateway, workflow, labelling, portal
until curl -sf -o /dev/null localhost:8080/actuator/health; do sleep 5; done; echo ready   # the ledger takes 1–2 min to start
```

Until the ledger is up, signing in fails with "service unavailable" (the gateway's `503`), not a password error.

Open **http://localhost:3000** and sign in as `operator`, `reconciler` or `auditor` (password = username; dev only, created at startup).

- API docs (Swagger UI): http://localhost:8000/swagger-ui.html
- Health and metrics: http://localhost:8001, :8091 and :8096 at `/actuator/health` and `/actuator/prometheus`

**Run the tests** (Docker must be running; Testcontainers starts real Postgres, Kafka and Redis):

```bash
(cd backend && ./gradlew build)      # ledger: 102 tests
(cd gateway && ./gradlew build)      # gateway: 75 tests
(cd workflow && ./gradlew build)     # workflow engine: 90 tests
(cd labelling && ./gradlew build)    # labelling: 90 tests
(cd frontend && npm ci && npm test && npm run build)   # portal: 55 tests, type check, production build
```

**Portal with hot reload** (the stack running): `cd frontend && npm install && npm run dev`, then open http://localhost:5173.

**Load tests** (k6 in Docker, against the running stack):

```bash
docker run --rm -i -e BASE_URL=http://host.docker.internal:8000 grafana/k6 run - <loadtest/ratelimit.js
docker run --rm -i -e HOST=host.docker.internal grafana/k6 run - <loadtest/workflow.js
docker run --rm -i --network stratum-platform_default -e LABELLING_URL=http://labelling:8095 -e LEDGER_URL=http://app:8080 \
  grafana/k6 run - <loadtest/labelling.js     # the network is <folder name>_default
```

## Results at a glance

| | |
|---|---|
| Automated tests | **412** (102 ledger, 75 gateway, 90 workflow, 90 labelling, 55 portal); all run against real Postgres, Kafka and Redis |
| Ledger races | 50 parallel transfers from an account that can afford 30: **exactly 30 succeed**, and the balance never goes negative. 50 opposing A→B / B→A transfers: no deadlock |
| Rate limiter overload | 401 requests at 4× the refill rate: **130 allowed**, exactly the 30-token burst plus 5/s × 20 s; a server-side `429` at p95 ≤ 45 ms |
| Labelling, 60 labellers | p95 145–294 ms to lease a task; **every invariant and every ledger balance checked after each of 16 runs, with no failures** |
| Labelling saturation | 42–44 tasks/s on a 4-core laptop running the whole stack |

Every number comes from a laptop running everything in Docker Desktop. The service READMEs describe each method in full.

## Lessons learned

- **Concurrency tests find what reviews miss.** `SKIP LOCKED` alone told labellers "nothing left" while other requests held the last items' locks. A 12-labeller race test caught it (109–117 of 120 annotations); the fix retries with a blocking lock when eligible items remain.
- **Check the test harness first.** The first workflow load test pushed every transfer through two accounts and measured the ledger's lock queue, not the engine. A Kafka healthcheck spawning a JVM every 5 s took 1.5 cores. Both were fixed before any result was trusted.
- **Published reference values make maths testable.** Krippendorff's alpha is checked against all four worked examples in the 2011 paper, one of them entered end to end through the HTTP API.

## Roadmap

- **Run on production-grade infrastructure and re-baseline.** The tail stalls were WAL `fsync` on a laptop's virtual disk. Next: managed Postgres, Helm charts, more than one replica per service (claims already use leases and `SKIP LOCKED`, so replicas are safe), and a hosted demo behind the link above.
- **Replace the shared HS256 secret with asymmetric keys.** The ledger would publish a JWKS and the other services would verify against it (or an external identity provider). Rotation would no longer mean redeploying every service.
- **Scale the event path.** Partition Kafka topics by tenant or project, replace polling relays with logical replication (CDC), and coalesce workflow wake-ups so on-demand claiming can be turned on.

## Repository layout

```
backend/     ledger API (Spring Boot) and its OpenAPI spec  → backend/README.md
gateway/     edge gateway and Redis rate limiter            → gateway/README.md
workflow/    multi-tenant workflow engine                   → workflow/README.md
labelling/   data-labelling platform                        → labelling/README.md
frontend/    React portal for all four, served by nginx     → frontend/README.md
loadtest/    k6 scripts: ratelimit.js, workflow.js, labelling.js
docker-compose.yml, .github/workflows/ci.yml, .env.example
```
