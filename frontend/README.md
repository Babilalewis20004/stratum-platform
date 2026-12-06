# Audit portal (`frontend/`)

**Stack:** React 19 · TypeScript 6 · Vite 8 · TanStack Query · React Router · client types generated from the OpenAPI spec

> Part of **[Stratum](../README.md)**. Run the whole stack with the [root quickstart](../README.md#quickstart).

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

## Development

Portal development with hot reload (with the gateway running on :8000):

```bash
cd frontend && npm install && npm run dev   # http://localhost:5173, proxies /api to the gateway on :8000
```
