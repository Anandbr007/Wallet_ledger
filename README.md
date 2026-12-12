# Wallet Ledger

The backend of a digital wallet. Users open wallets, top up, send money to each other and withdraw. Every rupee is
recorded twice (a debit and a matching credit), concurrent spending cannot overdraw a wallet, a retried request never
charges twice, a nightly job audits the books, risky transfers are held for review, and an LLM explains flags and
answers plain-English statement questions while the rules and the SQL stay in our hands.

Java 21, Spring Boot 3.5, PostgreSQL 15+, Flyway. There is no ORM: every query is plain SQL in a `JdbcClient` call and
every transaction is an explicit `TransactionTemplate`, so the money path can be read top to bottom in
`LedgerService.java`. Money is `BIGINT` paise everywhere.

## Run it

```bash
cp .env.example .env            # set DB_PASSWORD and ADMIN_TOKEN (and an LLM key if you want the AI features)
docker compose up --build       # Postgres + API on :8000 (Flyway migrates on start) + nightly worker
```

Optional load-test data (never on a live database): `docker compose --profile seed run --rm seed` creates 1,000 users,
2,000 wallets and 100,000 transfers.

Without Docker: start PostgreSQL 15+, then run `mvn package` and
`DATABASE_URL=jdbc:postgresql://localhost:5432/wallet DB_USER=... DB_PASSWORD=... ADMIN_TOKEN=... java -jar target/wallet-ledger-1.0.0.jar`.
Add `SPRING_PROFILES_ACTIVE=worker` for the nightly-job process.

### Configuration

| Variable | Purpose |
|---|---|
| `DATABASE_URL`, `DB_USER`, `DB_PASSWORD` | PostgreSQL connection (required) |
| `ADMIN_TOKEN` | secret for the admin endpoints (required) |
| `WITHDRAWAL_FEE_PAISE` | optional flat fee per withdrawal, default 0 |
| `LLM_PROVIDER` | `none` (default, AI features off) or `openai_compat` |
| `LLM_BASE_URL`, `LLM_API_KEY`, `LLM_MODEL` | any OpenAI-compatible endpoint (Groq, OpenRouter, Gemini, ...) |
| `RECON_CRON`, `WORKER_RUN_ON_START` | worker schedule, default `0 30 20 * * *` UTC (02:00 IST) |
| `DB_POOL_MAX` | connection pool size, default 20 |

Processes: the **API** (default profile), the **worker** (`worker` profile: no web server; runs reconciliation and the
flag-explanation job on a schedule) and the one-shot **seed** (`seed` profile).

## Design decisions

* **Idempotency** (every POST needs `Idempotency-Key: <uuid>`; missing or malformed is `400`):

  | Situation | Server does | Response |
  |---|---|---|
  | New key | inserts the key and runs the transfer in one transaction, saves the response, commits | `201` (or the operation's own status) |
  | Key seen, same body, completed | returns the saved response exactly, including the original `transfer_id` | original status |
  | Key seen, same body, still running | tells the client to retry shortly | `409` |
  | Key seen, different body | rejects the request; no money moves | `422` |

  Business errors such as `INSUFFICIENT_FUNDS` are saved and replayed too, so retrying after a top-up needs a fresh key.
* **Fraud rules** live in the `risk_rules` table (thresholds are data, tune with `UPDATE`, no deploy). They run inside the
  transfer transaction, after the sender's row is locked and before anything is written:

  | Rule | Fires when | Action |
  |---|---|---|
  | `VELOCITY` | more than 5 outgoing transfers from one wallet in 10 minutes | hold |
  | `AMOUNT_SPIKE` | amount is over 5x the wallet's 30-day average outgoing transfer (no history, no spike) | hold |
  | `NEW_RECIPIENT_LARGE` | first transfer to this recipient, above Rs 10,000 | flag, allow |

  A held transfer returns `202` and moves no money until an admin decides. It does not reserve funds: the balance is
  re-checked at release.
* **Authentication:** users send `X-User-Id`, admins send `X-Admin-Token`. Ownership checks and per-user idempotency scoping
  all key off the authenticated user id, so replacing the header lookup in `Auth.java` with real token verification is the
  only change needed (see Going live).
* **API.** Amounts are integer paise. Errors are always `{"code", "message", "request_id"}`.

  | Method | Path | Purpose | Key responses |
  |---|---|---|---|
  | POST | `/users` | create a user (admin token) | 201 |
  | POST | `/users/{id}/wallets` | open a wallet | 201 |
  | GET | `/wallets/{id}/balance` | current balance | 200 |
  | GET | `/wallets/{id}/statement` | entries, newest first, `?limit&offset` or `?cursor` | 200 |
  | POST | `/transfers/topup` | cash-in account to wallet | 201, 409, 422 |
  | POST | `/transfers` | wallet to wallet | 201, 202 (held), 409, 422 |
  | POST | `/transfers/withdraw` | wallet to cash-out account | 201, 422 |
  | POST | `/transfers/{id}/reverse` | reversal transfer pointing to the original (admin token) | 201, 409 |
  | GET | `/transfers/{id}` | the transfer, its entries and its status history | 200 |
  | POST | `/admin/reconciliation/run` | manual reconciliation run | 202 |
  | GET | `/admin/reconciliation/runs/{id}` | run report and issues | 200 |
  | GET | `/admin/risk/queue` | held and flagged transfers | 200 |
  | POST | `/admin/risk/{transfer_id}/decision` | body `{"decision": "release"}` or `{"decision": "reverse"}` | 200 |
  | POST | `/users/{id}/statement/ask` | plain-English statement Q&A | 200 |

  Request bodies: top-up and withdraw take `{"wallet_id", "amount", "note"?}`; transfers take
  `{"from_wallet_id", "to_wallet_id", "amount", "note"?}`. Insufficient funds is `422 INSUFFICIENT_FUNDS`; on a
  release or a reversal, where the cause is a conflict with what has happened since, it is `409`. A `reverse` decision on a
  held transfer cancels it (status `REJECTED`): no money had moved, so there is nothing to mirror.
* INR only. KYC status is stored. An optional flat withdrawal fee is posted to `FEE_REVENUE` as a third ledger line.
* **Statement Q&A definitions:** "sent" = completed peer transfers out of your wallets to another user; "received" = completed
  peer transfers in from other users (top-ups excluded); "largest" and "number of" cover every completed transfer touching
  your wallets. Dates are inclusive and mean days in India (Asia/Kolkata). A name like "Rahul" matches full names starting
  with Rahul, and the response lists who matched.
* Statement rows are ledger entries, so a withdrawal with a fee shows `amount + fee` on the wallet's line.

## Design questions

### Do we store each account's balance, compute it from entries, or both?

**Both.** `accounts.balance` is a stored copy of `SUM(credits) - SUM(debits)`, updated in the same transaction as the entries,
and the nightly job proves the copy still matches the entries.

| | Stored only | Computed only | Both (chosen) |
|---|---|---|---|
| Read a balance | O(1) | O(entries) per request: slow for old wallets | O(1) |
| Can it be wrong? | Yes, and nothing notices | Never (the entries are the truth) | Yes, but reconciliation notices within a day |
| Overdraft guard | A `CHECK (balance >= 0)` row constraint | Needs a lock *and* a scan to decide | `CHECK` plus `FOR UPDATE` on one row |
| Write cost | One extra `UPDATE` | None | One extra `UPDATE`, and a hot row per account |

The stored balance is what makes the "never below zero" rule a one-line database constraint and what makes the check under
a row lock O(1). The price is a redundant value that can drift (the naive-transfer experiment drifted by Rs 990) and a hot row.

### Why are user wallets and system accounts in the same table?

Because the ledger doesn't care who owns an account. A top-up is "debit `CASH_IN`, credit the wallet"; a withdrawal is
"debit the wallet, credit `CASH_OUT`"; a fee splits a credit to `FEE_REVENUE`. If system accounts lived in a second
table, `ledger_entries` and `transfers` would need two nullable foreign keys per account reference (and a `CHECK` that
exactly one is set), every balance query would be a `UNION`, and the "debits = credits" invariant would span two tables.
One table with `kind`, a `CHECK` on its shape (`user_id` set exactly for wallets) and a rule difference (system accounts
may go negative) keeps the double-entry code uniform.

### Which columns hold data we don't control? Why is none of them a primary key?

`users.email`, `users.phone` and `users.name` (and the free-text `transfers.note`). People change phone numbers and
emails, numbers get recycled by carriers, two users can share a name, and emails differ by case. A primary key is
copied into every foreign key (here: accounts, transfers, idempotency keys), so changing it would mean rewriting those
tables, and for a ledger that must never be rewritten. They are therefore plain columns with **unique indexes**
(`lower(email)`, `phone`) while every row has a system-generated `BIGINT` identity key we control.

### Which isolation level do transfers run at, and why?

**READ COMMITTED (the Postgres default) plus explicit row locks.** Lock order is ascending `account_id`, then the balance
is re-read from the locked row, then entries are written.

* The only contended resource is a wallet's balance, and `FOR UPDATE` serialises exactly that: concurrent spenders on one
  wallet *queue* instead of failing. After a wait, Read Committed re-evaluates the locked row, so the check sees the newest
  committed balance (Case 1 and the stampede in `docs/isolation.md`).
* Transfers between unrelated wallets never wait on each other.
* Fixed lock order prevents deadlock cycles: A->B and B->A transfers both lock the lower account id first.
* **Repeatable Read is worse here**: it also stabilises reads, but a second writer to the same row gets
  `40001 could not serialize access` (Case 2b), so you'd need `FOR UPDATE` plus a retry loop anyway.
* **Would Serializable be enough? Yes, correct, but it costs.** It needs no hand-placed locks for correctness, but
  it tracks read/write dependencies (the fraud rules read the `transfers` table too), can abort transactions that were
  actually fine (false positives; Case 3 aborts one of two), and *requires* a retry loop around every transfer. Under a
  100-way stampede on one wallet the abort rate would be high and throughput would collapse into retries. The claim above comes from the mechanism and the Case 3 transcript in `docs/isolation.md`.
  A narrow use for Serializable would be the invariants that span *different* rows (for example a per-user daily limit across
  wallets), where there is no single row to lock.
* The `CHECK (balance >= 0)` constraint and the deferred "debits = credits" trigger stay on as a net under the locking logic.

### Why does the idempotency design hold under a race?

The key row is inserted in the same transaction as the money movement. Two identical requests arrive together; the second
`INSERT ... ON CONFLICT DO NOTHING` blocks on the unique index until the first transaction ends. If the first committed the
second gets no row and replays the saved response; if the first rolled back (say a deadlock retry) the second proceeds. The
database picks the winner, and key and transfer commit atomically, so there is never a key without its transfer or the
reverse. An `IN_PROGRESS` state is therefore never visible to other sessions; the code still answers `409` if one is seen.

## Measurements

All on PostgreSQL 16, single local machine, so read them as relative (they are not production numbers).

### Reconciliation checks, `EXPLAIN ANALYZE` on 1,000,000 ledger entries (500,000 transfers)

| Check | Plan | Time | Without `ledger_entries(transfer_id)` |
|---|---|---|---|
| 1 Totals | parallel seq scan + aggregate | 110 ms | same |
| 2 Per-transfer balance | ordered index scan on `transfer_id` + group aggregate | 497 ms | seq scan + sort: 772 ms |
| 3 Stored balance | seq scan + hash aggregate by account, hash join | 172 ms | same |
| 4 Overdraft | same aggregate | 110 ms | same |
| 5a Transfers with no entries | merge join `transfers` to `ledger_entries(transfer_id)` | 622 ms | two seq scans: 1,028 ms |
| 5b Entries with no transfer | parallel hash anti join | 235 ms | same |

Every check can afford a full table scan: it's a nightly job and the worst case is about one second at 1M entries (cost
grows roughly linearly with rows). Checks 1, 3, 4 and 5b must read every entry whatever indexes exist (they aggregate over
all of them), so an index would not help. Only checks 2 and 5a benefit from an index, `ledger_entries(transfer_id)`, which
exists anyway for joins from entries to transfers. Checks 3 and 4 produce one row per account and could run on a read replica.

### Statement pagination: `OFFSET 100000` against a wallet with 200,461 entries

| Query | Rows the executor walks | Buffers touched | Time |
|---|---|---|---|
| `LIMIT 20 OFFSET 0` | 20 | 8 | 0.074 ms |
| `LIMIT 20 OFFSET 100000` | **100,020** | 1,937 | **15.4 ms** |
| cursor: `(created_at, id) < (last seen) LIMIT 20` (same page) | 20 | 4 | **0.034 ms** |

`OFFSET n` cannot jump: Postgres walks the index in order, fetches each row and throws the first `n` away, so the cost grows
with the page number (about 200x slower than page 1 and 450x slower than the cursor here, and linear in `n`). Cursor (keyset) pagination turns "skip n rows" into an index
condition on the same `(account_id, created_at, id)` index, so every page costs the same. Both are implemented:
`?limit=20&offset=N` and `?limit=20&cursor=<next_cursor from the previous page>`.

### Fraud rules: index and cost

| Rule | Query | Index that keeps it fast | Time (1M-entry ledger, a wallet with 150 transfers in 30 days) |
|---|---|---|---|
| `VELOCITY` | count outgoing transfers in the last 10 minutes | `transfers (from_account_id, created_at DESC, id DESC)` | 0.05 ms |
| `AMOUNT_SPIKE` | average outgoing amount over 30 days | same index | 0.2 to 1.0 ms |
| `NEW_RECIPIENT_LARGE` | has this sender completed a peer transfer to this recipient before | `transfers (from_account_id, to_account_id) WHERE status = 'COMPLETED'` | 0.05 ms warm (about 100 ms on a cold cache) |

`AMOUNT_SPIKE` is the only rule whose cost grows with the sender's activity: it reads every transfer in the 30-day window,
so it is proportional to how busy the wallet is. At a few hundred transfers a month it is negligible; for a wallet with
tens of thousands, keep a running average on the account row instead. All three run while the sender's row is locked, so a
concurrent transfer from the same wallet waits that long.

### What indexes cost on writes

Single-client money-path transfer latency: 1.28 ms with all five extra read-side indexes, 1.21 ms without three of them, 1.10 ms
without five (and 1.21 ms when restored). So each extra index costs roughly 3 to 5% on the write path, close to the run-to-run
noise (about 5%). Cheap per index, but it compounds, and bulk loads feel it more. Partial indexes (`WHERE status = 'HELD'`,
`WHERE status = 'COMPLETED'`) stay small and are cheaper to maintain.

## Trade-offs I made

* **Hot system accounts.** Every top-up locks the single `CASH_IN` row, so top-ups serialise globally (and withdrawals on
  `CASH_OUT`, fees on `FEE_REVENUE`). Fine at this scale; the fix is N sub-accounts per system account, chosen by hash of the
  wallet id, summed for reporting.
* **Deferred balance trigger.** The per-row constraint trigger re-sums a transfer's entries (2 or 3 rows) at commit. It is the
  database's last word on double entry, at a small per-insert cost.
* **LLM call inside the transaction** for Q&A (so a replayed key doesn't call the model twice). It holds a pooled connection
  for the model's latency (20 s timeout). A queue plus polling endpoint would fix it; I chose simplicity.
* **Reconciliation reports root causes separately.** One corrupted entry breaks its transfer, the global totals *and* the
  stored balance of its accounts. All rows are saved, but knock-on rows have `is_root = false`, and `problems_found` counts roots only.
  This is how "change one entry amount, delete one credit, change one stored balance" reports exactly three problems.
  Limitation: a genuinely wrong stored balance on an account that also touches a broken transfer is stored but marked as
  knock-on until the transfer problem is fixed.
* **Triggers are not the only wall.** The app's database role should also have `UPDATE`/`DELETE` revoked on `ledger_entries` (see Going live).
* **The LLM never decides.** Rules hold transfers; the model explains and answers. Its Q&A output is validated against a
  strict schema (unknown keys, bad dates or names are all rejected, so a smuggled `user_id` or SQL fragment is refused); the SQL
  is ours and always limited to the caller's accounts; the answer text is templated by us from database rows.

## Going live

What stands between this repository and real users' money, in order of importance.

### Must have before launch

1. **Real authentication.** Replace the `X-User-Id` header in `Auth.java` with verified identity: validate a signed JWT
   (Spring Security's OAuth2 resource server, or your identity provider's SDK) and take the user id from its subject claim.
   Never accept a user id from the client. Put admin access (reversals, risk decisions, reconciliation, creating users)
   behind SSO with roles and per-admin identity instead of one shared `ADMIN_TOKEN`; the audit trail already records the actor.
2. **HTTPS only.** Terminate TLS at a load balancer or reverse proxy (Nginx, Caddy, a cloud LB), redirect HTTP, set HSTS.
   Do not expose port 8000 directly.
3. **Secrets.** Keep `DB_PASSWORD`, `ADMIN_TOKEN` and `LLM_API_KEY` in a secret manager (not in `.env` on the server, not in git).
   Use a long random `ADMIN_TOKEN` (32+ characters) and rotate it.
4. **Managed PostgreSQL with backups.** Use a managed instance (RDS, Cloud SQL, Azure Database) with automated backups,
   point-in-time recovery, a standby in another zone, encryption at rest and TLS in transit (`?sslmode=require` in
   `DATABASE_URL`). Practise a restore before launch. The ledger is the business; losing it is not recoverable.
5. **Separate database roles.** Flyway should connect as an owner role; the running app and worker should use a restricted one:

   ```sql
   CREATE ROLE wallet_app LOGIN PASSWORD '...';
   GRANT USAGE ON SCHEMA public TO wallet_app;
   GRANT SELECT, INSERT ON ALL TABLES IN SCHEMA public TO wallet_app;
   GRANT UPDATE ON accounts, transfers, idempotency_keys, risk_flags, reconciliation_runs, job_locks TO wallet_app;
   GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO wallet_app;
   -- no UPDATE/DELETE on ledger_entries or transfer_status_audit, no TRUNCATE anywhere
   ```

   Then run the API with `DB_USER=wallet_app` and give Flyway its own credentials (`spring.flyway.user/password`).
6. **Reconciliation alerting.** The nightly job writes to `reconciliation_runs`. Page someone when `status <> 'OK'` or when no
   run has finished in the last 26 hours. A reconciliation run that nobody reads protects nothing.
7. **Rate limiting and abuse protection.** Limit requests per user and per IP at the gateway; limit login-less admin paths by
   IP allow-list or VPN. Add a cap on how many wallets a user can create.
8. **Observability.** Add `spring-boot-starter-actuator` and ship metrics (request rate and latency, error codes, hikari pool
   usage, transfers held, reconciliation result) to Prometheus/Grafana or your cloud's equivalent. Ship JSON logs to a central
   store. Every response carries a `request_id`; log it on every line so a support ticket can be traced.
9. **Compliance for holding customer money.** In India that usually means a licensed arrangement (for example RBI
   Prepaid Payment Instrument authorisation, or operating as a program manager under a licensed bank/PPI issuer), KYC
   enforced before top-ups and withdrawals (the `kyc_status` column exists; add the check in `LedgerService`), AML
   monitoring, data retention rules, and data stored in India. Get legal and compliance sign-off before taking real money.
10. **Real money rails.** `CASH_IN` and `CASH_OUT` are ledger accounts today. Connect them to a payment gateway or bank
    (UPI / IMPS / NEFT): top-ups should post only after the gateway's confirmed webhook (verify its signature, dedupe by the
    gateway's payment id through the same idempotency mechanism); withdrawals should become a pending payout with its own
    status and a settled/failed callback that posts a reversal on failure.

### Should have

* **Run more than one API instance** behind the load balancer (the design is stateless; locks live in Postgres). Run exactly
  one worker, or several: the `job_locks` row makes a second reconciliation exit instead of overlapping.
* **Connection pooling at scale.** Size `DB_POOL_MAX` against Postgres `max_connections` across all instances, or put PgBouncer
  in transaction mode in front (the app issues `SET LOCAL`-style settings with `set_config(..., true)`, which is safe there).
* **Load test** with the seed profile on a staging copy, at the peak traffic you expect, with the hot `CASH_IN` row in mind
  (see Trade-offs).
* **LLM data handling.** Only the transfer fields shown in `docs/` payloads and free-text notes are sent to the provider. Choose a
  provider whose terms meet your privacy policy, add it to your data-processing register, and consider redacting notes before
  sending. The AI features can be switched off with `LLM_PROVIDER=none` without affecting any money behaviour.
* **Graceful operations:** a runbook for held transfers (who reviews, within what time), reversals, and what to do when
  reconciliation reports a root problem. The job reports and never repairs, by design.
* **Idempotency key cleanup** on a schedule (`IdempotencyService.cleanupOldKeys`), and a retention/archival plan for
  `ledger_entries` (partition by month once it reaches hundreds of millions of rows).
* **Deploy pipeline:** build the image in CI (`.github/workflows/ci.yml` runs `mvn package`), push to a registry, deploy with
  rolling updates; Flyway applies migrations on start, so keep migrations backward compatible with the previous release.
* **CORS and security headers** if a browser app calls the API directly.

### Later

* Shard system accounts (N sub-accounts per system account chosen by hash of wallet id), then wallets (consistent hashing
  on `account_id`). Cross-shard transfers then need a saga: debit and credit as separate steps correlated by the idempotency
  key, with a reversal transfer as the compensation.
* A held-funds reservation instead of re-checking the balance at release; rule tuning from reviewer decisions; statement export.

## Repository map

```
src/main/java/com/ust/wallet/
  config/    AppProperties  LlmConfig  SchedulingConfig
  web/       PublicController  AdminController  Requests  Auth  GlobalExceptionHandler  RequestIdFilter  ApiException
  service/   LedgerService (the money path)  IdempotencyService  FraudService  ReconciliationService + ReconSql
             StatementService  QaService  RiskExplainService  UserService  NightlyJob  SeedRunner  SqlScripts
  llm/       LlmClient  OpenAiCompatClient  DisabledLlm  LlmException
src/main/resources/  application.yml  db/migration/V1__schema.sql  V2__reference_data.sql  seed/seed.sql
docs/        schema.md (nouns, cardinality, ER)  isolation.md (two-session lab)  er.png / er.mmd  raw outputs
sql_lab/     pgbench/psql scripts for the stampede, the naive version, the isolation lab and the reconciliation queries
```
