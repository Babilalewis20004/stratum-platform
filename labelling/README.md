# Data-labelling platform (`labelling/`)

> Part of **[Stratum](../README.md)**. Run the whole stack with the [root quickstart](../README.md#quickstart).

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

## Projects, items and annotations

- **The schema is fixed** when the project is created (2–50 labels, overlap 1–10). Changing labels halfway would make earlier and later annotations incomparable; the app's database role can't update them at all.
- **Imports are all or nothing.** Every bad line is reported at once (`line 4: externalId 'ok1' appears earlier in the file`), and if any line is bad nothing is imported. A line whose `externalId` is already in the project with the same text is counted as `alreadyPresent`; with a different text it is an error, never a silent overwrite.
- **Annotations are validated strictly:** a label must be one of the project's; spans use UTF-16 offsets (what a browser's `Selection` gives), stay inside the text, are non-empty, may touch but not overlap, may not split an emoji in two, and number at most 200. Unknown fields are errors (a misspelled `lable` isn't ignored). Spans are stored sorted, so equal answers compare equal, which week 2's agreement statistics need.

## Handing out work: leases

Each (item, labeller) pair has at most one **assignment**: `LEASED` (theirs until the lease ends, 10 minutes by default), `SUBMITTED`, `RELEASED` (skipped: never offered to them again) or `EXPIRED`.

- **Oldest items first, and items in progress are passed over.** Candidates are locked with `FOR NO KEY UPDATE SKIP LOCKED`, and the free slots are counted again *after* the lock, in a fresh statement. Counting in the same statement would use a snapshot taken before the lock was granted, which is how two labellers could both see the last slot.
- **"Nothing left" is only said when it's true.** `SKIP LOCKED` can find nothing while items still have room, if they're all locked by other requests at that moment. The concurrency test caught this: labellers were told they were done with 3–11 of 120 annotations still missing. Now, when the quick attempt finds nothing, the service checks without locks whether anything is still eligible; if so it tries again in a new transaction that *waits* for the locks, oldest item first, so two waiting requests can't deadlock.
- **One live task per labeller per project.** Asking again (a reload, a second tab) returns the same task; concurrent requests from one labeller are serialised by a transaction-scoped advisory lock.
- **Expired leases.** A lease that runs out keeps its slot until someone else needs it: then it is marked `EXPIRED` and the slot is reused, and the late submission is refused (`409 lease-expired`). If nobody needed the slot, the late submission is accepted.
- **Fenced by token.** Retaking an expired task issues a new lease token; the old one stops working (`409 stale-lease`). Submitting the same answer again returns the stored annotation (a retry after a lost response is harmless); a different answer is `409 already-submitted`.

## Invariants in the database

These hold whatever the service does, checked by tests that bypass it with raw SQL:

| Rule | How |
|---|---|
| An item never gets more annotations than its overlap | `BEFORE INSERT` trigger on `annotations`: locks the item row, counts, raises `check_violation` |
| A labeller annotates an item once | `UNIQUE (item_id, labeller_id)` on assignments and annotations |
| Annotations never change | `BEFORE UPDATE OR DELETE` trigger, which applies to the table's owner too |
| The service can't delete or rewrite | it connects as `labelling_app`: no `DELETE` anywhere, no `UPDATE` of item text or project labels |
| Importing twice adds nothing | `UNIQUE (project_id, external_id)` |

## Gold questions

A gold question is an item imported with its correct answer: `{"externalId": "g1", "text": "…", "gold": {"label": "positive"}}`. The answer is validated against the project's schema like any annotation, and fixed: the service's role can't update it.

- **Mixed into everyone's work.** One task in every `goldEvery` (a project setting, default 10) is a gold question, starting with the first, so accuracy is measured from the start. Only while ordinary work remains: gold alone would score people who produce nothing.
- **Indistinguishable.** A gold task looks exactly like any other. Each labeller gets them in their own stable shuffled order, so "the first gold question is the one about the weather" can't be passed around. For the same reason labellers have **no endpoint showing their own accuracy**: watching a gold count tick up after a submission would reveal which task was gold.
- **Answered by everyone.** Gold items have no overlap limit (the overlap trigger lets them through; each labeller still answers once), never become `COMPLETE`, and are left out of agreement and results.

## Quality (operators)

```bash
curl localhost:8095/admin/projects/$PROJECT/agreement -H "$H"                  # Krippendorff's alpha
curl "localhost:8095/admin/projects/$PROJECT/agreement?metric=interval" -H "$H" # for numeric labels: 1-5 stars
curl localhost:8095/admin/projects/$PROJECT/labellers -H "$H"                  # gold accuracy, agreement with the majority
curl localhost:8095/admin/projects/$PROJECT/results -H "$H"                    # JSON Lines: every complete item, its votes and consensus
```

- **Krippendorff's alpha** ([`Krippendorff.java`](src/main/java/com/labelling/quality/Krippendorff.java)): 1 is perfect agreement, 0 is chance, negative is worse than chance. It's built from a coincidence matrix, one unit at a time, so it handles items with different numbers of annotations (partly done items, skipped tasks) as the method intends. It's checked against all four worked examples in Krippendorff's *Computing Krippendorff's Alpha-Reliability* (2011): 0.095, 0.692, 0.743 nominal and 0.849 interval. One test enters the four-coder example **through the HTTP API**, a skipped task standing for each missing judgement, and gets the paper's numbers back. Alpha is `null`, not 1, when every value is the same, since nothing could have disagreed.
- **Spans: character by character.** Each character is a unit, valued with the label covering it or "none", so 2 labellers marking `Ada Lovelace` and `Ada` partly agree. Characters between consecutive span boundaries all carry the same values, so each stretch is added once, weighted by its length. A randomised test checks this gives exactly the character-by-character answer.
- **Gold accuracy** with a 95% Wilson interval: 1 right of 1 is [0.21, 1], not "100%". Spans also get partial credit (F1 over exact spans), so finding 2 of 3 entities scores 0.8.
- **Agreement with the majority** per labeller: catches someone who disagrees with everyone, even before any gold is answered.
- **Majority vote** ([`Votes.java`](src/main/java/com/labelling/quality/Votes.java)): the most-voted label. A tie has no consensus (`"consensus": null, "tie": true`): picking one would be a coin toss presented as a fact. For spans, every span chosen by more than half the annotations. That is always a valid annotation: any two majorities share a labeller, whose spans can't overlap.
- **Results** stream as JSON Lines in `externalId` order, read 500 items at a time, so a large project is never held in memory.

## Dawid-Skene

```bash
curl localhost:8095/admin/projects/$PROJECT/dawid-skene -H "$H"   # priors, each labeller's estimated accuracy and confusion matrix
```

Majority vote counts every labeller the same. [`DawidSkene.java`](src/main/java/com/labelling/quality/DawidSkene.java) (Dawid and Skene, 1979) estimates every item's true label and every labeller's **confusion matrix** together, by expectation-maximisation. It learns that one labeller is right 85% of the time, another answers at random and a third calls everything "positive". Their votes are weighed accordingly, so two careless votes can lose to one careful one.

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

## Adaptive overlap and disputes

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

## Disputes to the workflow engine (Kafka)

The outbox relay publishes to `labelling.events` in **the ledger's envelope** (`eventId`, `eventType`, `aggregateType`, `aggregateId`, `occurredAt`, `payload`), keyed by item. It marks an event sent only after the broker's acknowledgement, and a failed event stops the batch so order holds. The workflow engine now consumes both topics, so a tenant can route disputes with an ordinary definition:

```json
{"name": "dispute-review",
 "trigger": {"event": "labelling.item.disputed", "when": [{"path": "/projectName", "op": "eq", "value": "sentiment"}]},
 "steps": [{"id": "review", "type": "approval", "on": {"approved": "done", "rejected": "done"}},
           {"id": "done", "type": "end"}]}
```

The payload carries the project, item, vote counts, agreement and a reason ("the most popular answer had 60% of 5 annotations; 70% was needed"). Delivery is at least once; the engine's inbox makes it effectively once. The engine needed no new code to handle these events, only the second topic in its listener.

## Who may do what

- **Operators** (`/admin/**`): the ledger's `OPERATOR` JWT (same secret and issuer as the ledger), or `X-Admin-Token`. Other roles get `403`; forged tokens `401`.
- **Labellers** (`/api/**`): their own `lb_` key, stored only as a SHA-256 hash. A labeller can't see or submit someone else's task (`404`), and a labeller key doesn't open `/admin`.

## Paying labellers through the ledger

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

**The database keeps payouts honest** ([`V4__payouts.sql`](src/main/resources/db/migration/V4__payouts.sql)), whatever the service does:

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

## Metrics (Prometheus on the management port)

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

## Portal pages

Three pages in the audit portal, under **Labelling** (nginx sends `/lb/` to the service):

- **Projects** (operators): projects with their pay terms; a form to create one, with adaptive overlap and pay; labellers, each key shown once, and the ledger account each is paid into.
- **A project** (operators): live counts; JSON Lines import, checked line by line in the browser before sending; Krippendorff's alpha read against Krippendorff's thresholds (reliable from 0.8, tentative from 0.667); each labeller's gold accuracy **with its Wilson interval** and a `pay held` badge; Dawid-Skene's estimates and confusion matrices; disputes, resolved with one click (or by choosing spans); payouts with run and retry, each linked to its ledger transaction; results download.
- **Label** (labellers, with their own `lb_` key, kept in the browser tab only): pick a project and work. Classification by button or number key. Spans by selecting text: selections are trimmed of surrounding spaces and checked as the server checks them (UTF-16 offsets, no overlaps, no split emoji), so the server rarely has to refuse one. Skip, and see your payouts.

## Load test ([`loadtest/labelling.js`](../loadtest/labelling.js), k6)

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

**What the load test found and fixed.** The first runs managed 23 tasks/s with p95 over 2 s. A sampled `pg_stat_activity` and `EXPLAIN ANALYZE` showed the database spending its CPU on one line. Leasing a task excludes the items the labeller has already done or skipped, and no index covered that (`status IN ('SUBMITTED', 'RELEASED')`). So every request read **the whole `assignments` table, every project's**, two or three times. The cost grew with the platform's entire history, not with the project. [`V5`](src/main/resources/db/migration/V5__finished_assignments_index.sql) adds a partial index on the labeller's finished work in the project, and the query names the project. That query went from 11 ms to under 2 ms at 11,000 assignments, and stays there as history grows; the database's CPU under saturation dropped from 220% to 150%. Two theories were tested and ruled out on the way, each with a measurement:

- Locking 1 candidate row per request instead of 10: throughput barely changed.
- A connection pool of 30 instead of 10: unchanged, because the pool was only where the queue formed.

## Tests (90, real Postgres and Kafka via Testcontainers; the service connects as `labelling_app`)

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

## Roadmap

- [x] **Week 1:** a service with its own Postgres; labellers with API keys and operators with the ledger's JWT; projects with a fixed label schema (classification or spans); all-or-nothing JSONL import; leased tasks (`SKIP LOCKED`, recount after the lock, waiting fallback, token fencing, expiry); strictly validated annotations; overlap, one-per-labeller and immutability enforced in the database; Compose and CI
- [x] **Week 2:** gold questions (validated, fixed, mixed in one in `goldEvery`, indistinguishable, shuffled per labeller), accuracy with Wilson intervals and span partial credit, Krippendorff's alpha (nominal and interval; spans by character) tested against the published worked examples, majority vote with honest ties, JSON Lines results
- [x] **Week 3:** Dawid-Skene (MAP EM, gold fixed) tested on simulated crowds against the truth, adaptive overlap with bounds the database enforces, disputes and resolutions, an outbox relaying `labelling.item.disputed` to Kafka in the ledger's envelope, and the workflow engine consuming it
- [x] **Week 4:** paying labellers through ledger transfers (the payout id as the idempotency key, invariants in the database, quality holds from Wilson intervals), Prometheus metrics, portal pages (projects, quality, disputes, payouts, a labelling screen with span selection), a k6 load test that checks correctness and the money, and the missing index it found
