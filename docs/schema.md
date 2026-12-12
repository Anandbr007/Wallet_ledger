# Schema design (Milestone 1)

The schema was designed from the requirements before any application code. The migrations that build it
from an empty database are `migrations/001_schema.sql` (tables, constraints, triggers, indexes) and
`migrations/002_reference_data.sql` (admin user, three system accounts, default fraud rules).

## 1. Noun list: what became a table and why

Every noun in the requirements, and whether we need to store more about it than a single value.

| Noun | Table? | Reason |
|---|---|---|
| user | **`users`** | Has name, email, phone and KYC status (req. 1). |
| name, email, phone, KYC status | column of `users` | One value per user; nothing more to say about them. |
| wallet | **`accounts`** | A user has many; each has a currency, a label and a balance (req. 2). |
| system account (cash-in, cash-out, fee revenue) | **`accounts`** (same table) | Behaves exactly like a wallet in the ledger, but belongs to no user (req. 3). |
| currency | column of `accounts` | INR only, so a `CHECK`, not a table. A currencies table would be speculative. |
| balance | column of `accounts` | A derived value we choose to store; see question 1 below. |
| transfer | **`transfers`** | The business event: type, status, amount, time (req. 4). |
| transfer type, transfer status | columns of `transfers` | Small closed sets, enforced by `CHECK`. |
| ledger entry (debit/credit line) | **`ledger_entries`** | Two or more per transfer, each on one account (req. 5). |
| direction, amount | columns of `ledger_entries` | |
| reversal | `transfers` row of type `REVERSAL` | A reversal *is* a transfer that points at the original (`reverses_transfer_id`), so no extra table (req. 6). |
| idempotency key | **`idempotency_keys`** | Needs a request hash, a status and the saved response (req. 8). |
| statement | no table | A query over `ledger_entries` (req. 9). |
| reconciliation report | **`reconciliation_runs`** + **`reconciliation_issues`** | One row per run, one row per problem (req. 10). |
| job lock | **`job_locks`** | One row per job, locked with `FOR UPDATE NOWAIT` so only one run happens at a time. |
| fraud rule | **`risk_rules`** | Thresholds must live in data, not code (req. 11). |
| fraud flag | **`risk_flags`** | Which rule fired on which transfer, plus the LLM's explanation and label. |
| status change | **`transfer_status_audit`** | Who changed a transfer's status, and when (req. 13). |
| question / answer | no table | Computed on demand from the ledger (req. 12). |

## 2. Cardinality and where each foreign key goes

| Pair | Cardinality | Foreign key placed on |
|---|---|---|
| user to wallet | 1 : M (a user has many wallets; a wallet has exactly one owner or none) | `accounts.user_id` (the "many" side). NULL for system accounts. |
| account to ledger entry | 1 : M | `ledger_entries.account_id`. Each entry is on exactly one account. |
| transfer to ledger entry | 1 : M (2 or more; 0 while a transfer is `HELD`) | `ledger_entries.transfer_id`. |
| account to transfer | two 1 : M relationships (source and destination) | `transfers.from_account_id`, `transfers.to_account_id`. |
| user to transfer | 1 : M (who initiated it) | `transfers.initiated_by`. |
| transfer to its reversal | 1 : 1 optional | `transfers.reverses_transfer_id`, made `UNIQUE` so a transfer can be reversed only once. |
| transfer to status audit | 1 : M | `transfer_status_audit.transfer_id`. |
| transfer to risk flag | 1 : M (several rules can fire) | `risk_flags.transfer_id`. |
| user to idempotency key | 1 : M | `idempotency_keys.user_id`, with `UNIQUE (user_id, key)`. |
| reconciliation run to issue | 1 : M | `reconciliation_issues.run_id`. |

There is **no M:N** relationship, so no mapping table. The closest candidate was "transfer to account", which
looks M:N (a transfer touches several accounts, an account is in many transfers). That relationship carries its
own data (direction and amount), so it already has a table: `ledger_entries` *is* the mapping table.

## 3. ER diagram

![ER diagram](er.png)

The source is `er.mmd` (Mermaid); it renders directly on GitHub.

## 4. What the database enforces by itself

| Rule | Mechanism |
|---|---|
| Amounts are positive; direction is stored separately | `CHECK (amount > 0)`, `CHECK (direction IN ('D','C'))` |
| A user wallet's balance can never go below zero; system accounts may | `CHECK (kind = 'SYSTEM' OR balance >= 0)` |
| A wallet has a user, a system account has none | `accounts_kind_shape` `CHECK` |
| Ledger entries can be inserted but never updated, deleted or truncated | `BEFORE UPDATE OR DELETE` row trigger and `BEFORE TRUNCATE` statement trigger raise `restrict_violation` |
| Debits equal credits for every transfer | **deferred constraint trigger** on `ledger_entries`: checked at `COMMIT`, so the database refuses to commit an unbalanced transfer however it was written |
| A transfer's amount, accounts and time never change; status moves only `HELD` to `COMPLETED`/`REJECTED`, `COMPLETED` to `REVERSED` | `BEFORE UPDATE` trigger on `transfers`; deletes forbidden |
| Every status change is audited with who and when | `AFTER INSERT OR UPDATE` trigger writes `transfer_status_audit` (actor passed via `set_config('app.actor', ...)`) |
| An idempotency key is unique per user | `UNIQUE (user_id, key)` |
| A transfer can be reversed once | partial unique index on `reverses_transfer_id` |
| Email and phone are unique (email case-insensitively) | unique indexes on `lower(email)` and `phone` |
| System accounts are unique and fixed | unique partial index on `system_code`, `CHECK` on the three allowed codes |

Checked against Postgres 16 by attempting each forbidden operation directly in SQL.

## 5. Signed amounts or amount + direction?

We store a **positive amount and a separate direction** (`D`/`C`).

* A positive-only `CHECK (amount > 0)` rejects zero and flipped-sign mistakes at the database. With signed amounts a
  wrongly signed line is still "valid" and silently reverses the meaning of a row.
* Reading a row is unambiguous ("debit of 500"), and it matches how accountants and auditors read a ledger.
* The cost is a `CASE direction WHEN 'C' THEN amount ELSE -amount END` whenever we need a signed sum. The nightly
  checks and the balance update use exactly that expression.

Convention: **balance = credits − debits**. A top-up debits `CASH_IN` (it goes negative: the platform owes the
world money it received) and credits the wallet.

## 6. Indexes, and what each costs

Every index slows every insert into its table, so each exists for a named query.

| Index | Query it serves |
|---|---|
| `ledger_entries (account_id, created_at DESC, id DESC)` | The statement: `WHERE account_id = ? ORDER BY created_at DESC, id DESC LIMIT n`, and keyset (cursor) pagination on the same columns |
| `ledger_entries (transfer_id)` | Join back to the transfer; per-transfer balance check; reconciliation checks 2 and 5 |
| `transfers (from_account_id, created_at DESC, id DESC)` | Fraud velocity and fan-out rules; Q&A "sent" |
| `transfers (to_account_id, created_at DESC, id DESC)` | Q&A "received" |
| `transfers (from_account_id, to_account_id) WHERE status = 'COMPLETED'` | New-recipient rule (partial: smaller, cheaper to maintain) |
| `transfers (created_at) WHERE status = 'HELD'` | Admin review queue (partial: nearly empty) |
| unique indexes on users, accounts, idempotency keys, reversals | Constraints (they double as lookups) |

Measured cost of the five extra read-side indexes on the money path is in the README.
