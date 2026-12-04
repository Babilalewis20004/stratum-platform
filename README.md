# Double-Entry Ledger & Reconciliation

An immutable, double-entry ledger with ledger rules enforced in **both** the application and PostgreSQL.

**Stack:** Java 21 · Spring Boot 4.2 · Spring Data JPA · Spring Security · Flyway · PostgreSQL 16 · Testcontainers · springdoc-openapi

## Quick start

```bash
docker compose up -d --build          # Postgres + API on :8080
curl localhost:8080/actuator/health
```

Interim dev users (HTTP Basic): `operator/operator` (read + write), `auditor/auditor` (read-only).
Swagger UI: http://localhost:8080/swagger-ui.html · Spec: [`backend/openapi.json`](backend/openapi.json)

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

## Tests

```bash
cd backend && ./gradlew build     # needs Docker running (Testcontainers)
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
- [ ] **Week 3:** CSV / webhook settlement import, matching engine, discrepancy API, roles, keyset pagination, outbox events
- [ ] **Week 4:** React + TypeScript audit portal with a generated client
