# Isolation levels, seen with two psql sessions (Milestone 2, Step 1)

Everything below is real output from PostgreSQL 16, captured by `sql_lab/isolation_lab.sh` (run it yourself with
`PGHOST=... PGUSER=... bash sql_lab/isolation_lab.sh`; the full raw transcript is in `docs/isolation_lab_raw_output.txt`).
Session A and session B are two separate `psql` processes. B is started one second after A so the interleaving is the
same every time. Wallet 4 starts with 50,000 paise.

**Reading the transcripts:** each block shows what was typed into a session (the `--` comments say what is happening in
the *other* session at that moment) followed by what Postgres printed.

## Case 1: READ COMMITTED (the Postgres default)

A reads the balance, B subtracts 1,000 and commits, A reads again inside the same transaction.

```text
----- session A -----
BEGIN;                                              -- default: READ COMMITTED
SELECT balance FROM accounts WHERE id = 4;          -- (1) first read
 balance 
---------
   50000
(1 row)
SELECT pg_sleep(2);                                 -- B updates + commits during this sleep
 pg_sleep 
----------
 
(1 row)
SELECT balance FROM accounts WHERE id = 4;          -- (2) second read
 balance 
---------
   49000
(1 row)
COMMIT;
----- session B -----
UPDATE accounts SET balance = balance - 1000 WHERE id = 4;   -- autocommit
```

**Yes, A sees a different value (50,000, then 49,000).** At Read Committed every *statement* gets a fresh snapshot, so a
second read inside the same transaction sees whatever has been committed in between (a non-repeatable read). This is why
"read the balance, then decide" is unsafe without a lock.

## Case 2: REPEATABLE READ, same steps

```text
----- session A -----
BEGIN ISOLATION LEVEL REPEATABLE READ;
SELECT balance FROM accounts WHERE id = 4;          -- (1) first read
 balance 
---------
   50000
(1 row)
SELECT pg_sleep(2);                                 -- B updates + commits during this sleep
 pg_sleep 
----------
 
(1 row)
SELECT balance FROM accounts WHERE id = 4;          -- (2) second read
 balance 
---------
   50000
(1 row)
COMMIT;
----- session B -----
UPDATE accounts SET balance = balance - 1000 WHERE id = 4;   -- autocommit
```

**No: A sees 50,000 both times.** At Repeatable Read the whole transaction uses one snapshot, taken when its first query
runs. A never sees B's commit, even though it is committed and visible to everyone else.

### Case 2b: a stable read is not a lock

```text
----- session A -----
BEGIN ISOLATION LEVEL REPEATABLE READ;
SELECT balance FROM accounts WHERE id = 4;          -- snapshot taken here
 balance 
---------
   50000
(1 row)
SELECT pg_sleep(2);                                 -- B commits an update to the same row
 pg_sleep 
----------
 
(1 row)
UPDATE accounts SET balance = balance - 1000 WHERE id = 4;   -- A tries to write the row B changed
psql:/tmp/c2bA.sql:4: ERROR:  could not serialize access due to concurrent update
COMMIT;
----- session B -----
UPDATE accounts SET balance = balance - 1000 WHERE id = 4;   -- autocommit
```

A read the old balance, then tried to write the row B had already changed. Postgres refuses with
`could not serialize access due to concurrent update` (SQLSTATE `40001`) instead of silently overwriting B's work. That is
safe, but it means that under Repeatable Read, concurrent spenders on one wallet would **fail and need a retry loop**
rather than queue.

## Case 3: SERIALIZABLE (write skew)

Each session reads *both* wallets (total 100,000) and then drains a *different* one by 50,000, each believing the other
wallet still holds the money. Under Repeatable Read both would commit and the invariant "total >= 50,000" would silently break.

```text
----- session A -----
BEGIN ISOLATION LEVEL SERIALIZABLE;
SELECT sum(balance) AS total_a_sees FROM accounts WHERE id IN (4,5);   -- A reads both wallets
 total_a_sees 
--------------
       100000
(1 row)
SELECT pg_sleep(2);
 pg_sleep 
----------
 
(1 row)
UPDATE accounts SET balance = balance - 50000 WHERE id = 4;            -- ...and writes wallet 4 based on that read
psql:/tmp/c3A.sql:4: ERROR:  could not serialize access due to read/write dependencies among transactions
DETAIL:  Reason code: Canceled on identification as a pivot, during write.
HINT:  The transaction might succeed if retried.
COMMIT;
----- session B -----
BEGIN ISOLATION LEVEL SERIALIZABLE;
SELECT sum(balance) AS total_b_sees FROM accounts WHERE id IN (4,5);   -- B reads both wallets
 total_b_sees 
--------------
       100000
(1 row)
UPDATE accounts SET balance = balance - 50000 WHERE id = 5;            -- ...and writes wallet 5 based on that read
COMMIT;
```

**B commits; A is cancelled** with `could not serialize access due to read/write dependencies among transactions`
(SQLSTATE `40001`, "Canceled on identification as a pivot, during write"). The HINT says it: the transaction "might succeed
if retried". Postgres detected that the two transactions could not be arranged in any serial order and aborted one.

## Case 4: REPEATABLE READ with a join

The same experiment with a query that joins two tables (`accounts` and `users`). B changes **both** tables and commits.

```text
----- session A -----
BEGIN ISOLATION LEVEL REPEATABLE READ;
SELECT a.id, a.balance, u.name FROM accounts a JOIN users u ON u.id = a.user_id WHERE a.id = 4;   -- snapshot taken here (join of 2 tables)
 id | balance | name 
----+---------+------
  4 |   50000 | Asha
(1 row)
SELECT pg_sleep(2);                                 -- B commits changes to BOTH tables
 pg_sleep 
----------
 
(1 row)
SELECT a.id, a.balance, u.name FROM accounts a JOIN users u ON u.id = a.user_id WHERE a.id = 4;
 id | balance | name 
----+---------+------
  4 |   50000 | Asha
(1 row)
COMMIT;
----- session B -----
BEGIN;
UPDATE accounts SET balance = balance - 1000 WHERE id = 4;
UPDATE users SET name = 'Asha (renamed)' WHERE id = 2;
COMMIT;
```

**The guarantee still holds.** The snapshot belongs to the transaction, not to a table: A's second join returns the old
balance *and* the old name even though both tables changed underneath it.

### Case 4b (a gotcha): the snapshot starts at the first query, not at BEGIN

```text
----- session A -----
BEGIN ISOLATION LEVEL REPEATABLE READ;
-- shell sleep (not a query): B commits BEFORE A's first query
\! sleep 2
SELECT balance FROM accounts WHERE id = 4;          -- snapshot is taken only now, so A sees B's change
 balance 
---------
   49000
(1 row)
SELECT pg_sleep(1);
 pg_sleep 
----------
 
(1 row)
SELECT balance FROM accounts WHERE id = 4;
 balance 
---------
   49000
(1 row)
COMMIT;
----- session B -----
UPDATE accounts SET balance = balance - 1000 WHERE id = 4;   -- autocommit
```

A ran `BEGIN ISOLATION LEVEL REPEATABLE READ`, then waited (with a shell sleep, so no query ran) while B committed. When A
finally ran its first query it saw B's commit (49,000), and kept seeing it. "Repeatable" means repeatable *after the first
read*, not "frozen since BEGIN".

## Step 2: break it first (no locks)

`sql_lab/naive.pgbench` is the simple transfer the obvious first version: read the balance, check it in the client, then
write. 100 concurrent Rs 10 transfers out of a Rs 500 wallet (`pgbench -c 100 -j 8 -t 1`):

```text
 peer_transfers_committed | wallet_a_stored_balance | wallet_a_computed_from_ledger | total_debits | total_credits
--------------------------+-------------------------+-------------------------------+--------------+---------------
                      100 |                   49000 |                        -50000 |       150000 |        150000
```

* **100 transfers succeeded** from a wallet that can fund only 50: a Rs 500 overdraft.
* The ledger says the wallet is at **-50,000** paise; the stored balance says **+49,000**. Almost every update overwrote the
  others' work with a stale value (a *lost update*), so the stored balance is simply wrong.
* Debits still equal credits (150,000 = 150,000): double entry alone does **not** catch this. The overdraft and the
  stored-balance mismatch are exactly what reconciliation checks 3 and 4 exist to find.
* `CHECK (balance >= 0)` did not save us either, because each racer wrote an absolute value that was itself non-negative.

## Step 3: the fix (`sql_lab/locked.pgbench`, the same statements as `LedgerService.java`)

`SELECT ... FOR UPDATE` on both account rows in ascending id order, re-read the balance from the locked row, reject if short,
insert transfer and entries, update balances, commit.

```text
 peer_transfers_committed | wallet_a_stored_balance | wallet_a_computed_from_ledger | total_debits | total_credits
--------------------------+-------------------------+-------------------------------+--------------+---------------
                       50 |                       0 |                             0 |       100000 |        100000
```

Exactly 50 succeed, the wallet ends at exactly Rs 0, the stored balance equals the ledger, and debits equal credits. The
stampede passes 20 runs in a row (`bash sql_lab/stampede_20x.sh`; columns are transfers, stored balance, balance
computed from the ledger, total debits, total credits):

```text
run 1 OK  (50,0,0,100000,100000)
run 2 OK  (50,0,0,100000,100000)
run 3 OK  (50,0,0,100000,100000)
run 4 OK  (50,0,0,100000,100000)
run 5 OK  (50,0,0,100000,100000)
run 6 OK  (50,0,0,100000,100000)
run 7 OK  (50,0,0,100000,100000)
run 8 OK  (50,0,0,100000,100000)
run 9 OK  (50,0,0,100000,100000)
run 10 OK  (50,0,0,100000,100000)
run 11 OK  (50,0,0,100000,100000)
run 12 OK  (50,0,0,100000,100000)
run 13 OK  (50,0,0,100000,100000)
run 14 OK  (50,0,0,100000,100000)
run 15 OK  (50,0,0,100000,100000)
run 16 OK  (50,0,0,100000,100000)
run 17 OK  (50,0,0,100000,100000)
run 18 OK  (50,0,0,100000,100000)
run 19 OK  (50,0,0,100000,100000)
run 20 OK  (50,0,0,100000,100000)
```

