# Double-Entry Ledger & Reconciliation

An immutable, double-entry ledger with ledger rules enforced in **both** the application and PostgreSQL.

**Backend:** Java 21 · Spring Boot 4.2 · Spring Data JPA · Spring Security · Flyway · PostgreSQL 16 · Testcontainers · springdoc-openapi
**Portal:** React 19 · TypeScript 6 · Vite 8 · TanStack Query · React Router · client types generated from the OpenAPI spec

## Quick start

```bash
docker compose up -d --build          # Postgres, Redis, ledger API, gateway, portal
```

Open **http://localhost:3000** and sign in as `operator`, `reconciler` or `auditor` (password = username, dev only).
Swagger UI: http://localhost:8000/swagger-ui.html · Spec: [`backend/openapi.json`](backend/openapi.json)

```
browser ─► :3000 nginx (portal) ─┐
curl    ─► :8000 gateway ◄───────┘──► :8080 ledger API ──► Postgres
                │
                └──► Redis (rate-limit buckets)
```

The ledger stays reachable directly on :8080 for debugging. Everything else, including the portal, goes through the gateway.

Portal development with hot reload (with the API running on :8080):

```bash
cd frontend && npm install && npm run dev   # http://localhost:5173, proxies /api to :8080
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

How the portal stays honest:

- **Exact types end to end:** `npm run generate:api` turns `backend/openapi.json` into `src/api/schema.d.ts`. The backend publishes every response field as required, and marks only genuinely nullable ones as `T | null` (`@ApiNullable`), so TypeScript knows exactly what can be missing. `Idempotency-Key` is a *required* typed header, so a transfer call that forgets it doesn't compile.
- **CI drift checks:** the backend job fails if `openapi.json` doesn't match the code, and the frontend job fails if `schema.d.ts` doesn't match `openapi.json`.
- **Money never touches floating point:** amounts stay integer minor units. Formatting and parsing use string and BigInt arithmetic, decimals per currency come from `Intl` (JPY has 0), and input with too many decimals is rejected, not rounded.
- **Sessions:** the JWT is held in `sessionStorage` (cleared when the tab closes) and dropped on expiry or on any 401. The API's 401 carries a `Bearer` challenge, never `Basic`, so a wrong password shows the portal's own message instead of the browser's native login pop-up.
- **Same origin:** nginx serves the built portal and proxies `/api`, as does Vite in development, so the API needs no CORS configuration.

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

State changes append an event to `outbox_events` **in the same database transaction**: `journal.transaction.posted`, `journal.transaction.reversed`, `settlement.matched`, `settlement.discrepancy_flagged` and `settlement.written_off`. A relay polls with `FOR UPDATE SKIP LOCKED` and hands events to an `OutboxPublisher`, a logger for now. A message broker replaces it in the workflow-engine project. Delivery is at-least-once; consumers de-duplicate on `event_id`.

## API gateway and distributed rate limiter (`gateway/`)

Spring Cloud Gateway (reactive, Netty) in front of the ledger. Rate limiting uses its own **token bucket in Redis**, so every gateway instance enforces one shared limit.

```bash
curl -i -u auditor:auditor localhost:8000/api/v1/accounts
# RateLimit-Limit: 30   RateLimit-Remaining: 29   RateLimit-Reset: 1
```

**Policy** (`gateway.rate-limit.policies.default` in [`application.yml`](gateway/src/main/resources/application.yml)): a request must pass **both** buckets.

| Bucket | Keyed by | Burst | Sustained | Stops |
|---|---|---|---|---|
| per IP | client address | 120 | 20/s | One machine flooding, including with made-up credentials |
| per client | hash of the `Authorization` header (anonymous requests fall back to IP) | 30 | 5/s | One user or token hogging the API |

Over the limit, the gateway answers **`429`** itself and the ledger never sees the request. The response carries `Retry-After`, the `RateLimit-*` headers and the same RFC 9457 problem JSON the ledger uses. API docs aren't limited, and paths outside the routes are `404` without being proxied.

**How the limiter works** ([`token_bucket.lua`](gateway/src/main/resources/scripts/token_bucket.lua)):

- **One atomic Lua call per request.** It refills each bucket for the time elapsed, checks it, and charges it. With no read-then-write gap, concurrent requests on any number of instances can't both spend the last token.
- **All-or-nothing across buckets.** Tokens are taken only if *every* bucket can pay, so a request refused by the per-client bucket costs nothing in the per-IP one.
- **Redis's clock (`TIME`), never the gateway's.** Instances with skewed clocks still agree on how much has refilled.
- **No timers.** Tokens are computed lazily from the elapsed time. Each key expires once its bucket would be full again, so Redis holds state only for recently active clients.
- **Clients keyed by a credential hash, not the claimed identity.** The gateway doesn't verify passwords (the ledger does). Keying on the user name would let anyone send `operator:wrong` until the real operator is locked out. A hash means sharing a bucket requires the exact credential. The per-IP bucket covers the opposite trick of inventing new credentials.
- **`X-Forwarded-For` is trusted only as far as configured** (`TRUSTED_PROXIES`, 1 behind the portal's nginx). The gateway reads the entry appended by the outermost trusted proxy; anything further left is client-supplied and ignored. The gateway must therefore only be reachable through that proxy (port 8000 is published for local use only).
- **If Redis is down or slower than 250 ms:** `fail-open: true` (default) passes traffic through unlimited and logs it, favouring availability. `fail-open: false` answers `503`, favouring protection.

**Tests** (real Redis via Testcontainers):

- **Two gateway instances** (separate connection pools) fire 400 concurrent requests at a 50-token bucket. Exactly 50 are allowed.
- The burst, then continuous refill, then `Retry-After` for a multi-token cost. A refusal charges no other bucket, and idle keys expire.
- End to end over HTTP against a stub ledger:
  - `429`s never reach the upstream.
  - Each credential has its own bucket.
  - Wrong-password guesses don't drain the real user's bucket.
  - Rotating credentials or spoofing `X-Forwarded-For` still hits the per-IP limit.
- With Redis unreachable, fail-open returns `200` without headers, and fail-closed returns `503` without touching the ledger.

## Tests

```bash
cd backend && ./gradlew build     # needs Docker running (Testcontainers)
cd gateway && ./gradlew build     # Redis via Testcontainers
cd frontend && npm test           # money, API error and session unit tests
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

### Gateway

- [x] **Week 1:** Spring Cloud Gateway in front of the ledger, a multi-bucket Redis token bucket (atomic Lua, Redis clock), `429` with `Retry-After` and `RateLimit-*`, fail-open or fail-closed, a two-instance test, Compose and CI
- [ ] **Week 2:** a sliding-window limiter, per-route and per-role policies (tighter on money-moving POSTs), runtime reload of limits
- [ ] **Week 3:** a circuit breaker and timeouts in front of the ledger, JWT verified at the edge (bucket by verified subject), request IDs, access logs
- [ ] **Week 4:** metrics (Micrometer and Prometheus), a live limiter page in the portal, a k6 load test
