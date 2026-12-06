# Workflow engine (`workflow/`)

> Part of **[Stratum](../README.md)**. Run the whole stack with the [root quickstart](../README.md#quickstart).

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

## Definitions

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

## Exactly-once effects from at-least-once delivery

Kafka redelivers records after a crash or a consumer-group rebalance. For each event, in **one database transaction**, the engine:

1. Inserts it into `inbox_events`, keyed by the ledger's `eventId`. If it's already there, this is a redelivery and nothing else happens.
2. Starts an instance of each matching definition. `UNIQUE (definition_id, event_id)` is a second line of defence.

The offset is committed only after that transaction commits (`ack-mode: record`). A crash in between means a redelivery that the inbox absorbs. The inbox and the instances can never disagree.

## When an event can't be processed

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

## Running instances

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

## Approvals

```bash
curl -s "localhost:8090/api/v1/approvals?status=PENDING" -H "Authorization: Bearer $KEY"
curl -s -X POST localhost:8090/api/v1/approvals/$ID/decision -H "Authorization: Bearer $KEY" \
     -H 'Content-Type: application/json' -d '{"decision": "reject", "decidedBy": "ana", "comment": "unknown beneficiary"}'
```

- Reaching an `approval` step opens one approval (`UNIQUE (instance_id, step_id)`, so a repeated step finds the existing one).
- A decision and the step's own "now wait" checkpoint both lock the instance row first, so a decision that arrives while the step is running still wakes the instance. A second decision is a `409`.
- An undecided approval expires at its timeout and takes the `timeout` path.

## Sagas: undoing completed steps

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

## Calling the ledger

`ledger.reverse` calls `POST /api/v1/transactions/{id}/reversals`, and `ledger.transfer` calls `POST /api/v1/transfers`. Both send an `Idempotency-Key` derived from the instance and step (`UUID.nameUUIDFromBytes(instanceId:stepId)`), so a step repeated after a crash replays the ledger's first answer instead of posting twice.

| Ledger answer | Outcome |
|---|---|
| `201`, or a replay of the same key | Posted; next step |
| `409`, and the transaction is already `REVERSED` | Done already; next step |
| Any other `409` or `4xx` | The instance fails with the ledger's reason |
| `401` | Token dropped, retried at once with a fresh one |
| `408`, `429`, `5xx`, timeout, connection refused | Retried with backoff (honouring `Retry-After`) |

## Instance API

- `GET /api/v1/instances/{id}`: status, current step, `dueAt`, `attempts`, `lastError`, `cancelRequested`, `completedAt`.
- `GET /api/v1/instances/{id}/history`: the append-only timeline (`STARTED`, `STEP_COMPLETED`, `TIMER_SET`, `WAITING`, `APPROVAL_DECIDED`, `RETRY_SCHEDULED`, `RECOVERED`, `CANCEL_REQUESTED`, `COMPENSATING`, `UNDONE`, `COMPENSATED`, `COMPENSATION_FAILED`, `COMPLETED`, `FAILED`, `CANCELLED`).
- `POST /api/v1/instances/{id}/cancel`:
  - `200` if it stopped (or started undoing its transfers) at once.
  - `202` if a step is running; it stops when that step finishes.
  - `409` once it has finished or is already compensating.

## Tenants and row-level security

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

## Metrics (Prometheus on the management port)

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

## Load test ([`loadtest/workflow.js`](../loadtest/workflow.js), k6)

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

## Tests (90, real Postgres and Kafka via Testcontainers; the ledger is a local stub server; the application connects as `workflow_app`, so row-level security applies throughout)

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

## Roadmap

- [x] **Week 1:** Kafka (KRaft) in Compose; the ledger's outbox relay publishes to `ledger.events` (ack before marking published, keyed by aggregate); a workflow service with its own Postgres; tenants with API keys; versioned, strictly validated JSON definitions; exactly-once instance creation from at-least-once delivery (inbox plus unique constraint); a dead-letter topic
- [x] **Week 2:** the execution engine: durable steps claimed with `SKIP LOCKED`, leases fenced by token, approvals, timers, branches, retries with backoff, calling the ledger (reversal with an idempotency key), instance history and cancel
- [x] **Week 3:** Postgres row-level security per tenant (a non-owner app role, fail-closed scopes), exact per-tenant concurrency quotas and round-robin fair claiming, sagas (`ledger.transfer` undone newest first on failure or cancel, cancel-at-checkpoint), dead-letter listing and replay, crash-recovery tests
- [x] **Week 4:** Prometheus metrics (per-tenant e2e, event lag and claim delay histograms, backlog gauges), operators signing in with the ledger's JWT (`OPERATOR` role, replays audited by name), portal pages (instances, live timeline with cancel, approval inbox, tenants and quotas, dead-letter replay), a k6 load test with noisy and quiet tenants, batch offset commits, an optional wake-up poller measured and left off
