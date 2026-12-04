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
curl -u operator:operator -H 'Content-Type: application/json' localhost:8080/api/v1/transfers \
  -d '{"debitAccountId":"<cash>","creditAccountId":"<alice>","amountMinorUnits":10000,"currency":"GBP","referenceCode":"DEP-1"}'
```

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

**Sign convention:** ASSET and EXPENSE accounts are debit-normal; LIABILITY, EQUITY and REVENUE are credit-normal. Balances are stored in the account's normal sign, so a customer's deposit (a LIABILITY to us) shows as a positive balance.

## Roadmap

- [x] **Week 1:** schema, invariants in the database, core posting engine, CI, OpenAPI
- [ ] **Week 2:** `Idempotency-Key` handling, concurrency tests (50 threads, A↔B deadlock test), reversals
- [ ] **Week 3:** CSV / webhook settlement import, matching engine, discrepancy API, roles, keyset pagination, outbox events
- [ ] **Week 4:** React + TypeScript audit portal with a generated client
