# Double-Entry Ledger & Reconciliation

An immutable, double-entry ledger with ledger rules enforced in **both** the application and PostgreSQL.

**Stack:** Java 21 · Spring Boot 4.2 · Spring Data JPA · Spring Security · Flyway · PostgreSQL 16 · Testcontainers · springdoc-openapi

> Part of **[Stratum](../README.md)**. Run the whole stack with the [root quickstart](../README.md#quickstart).

Swagger UI: http://localhost:8000/swagger-ui.html · Spec: [`backend/openapi.json`](openapi.json)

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
