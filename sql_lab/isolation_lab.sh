#!/usr/bin/env bash
# Two-session isolation lab. Session A and B are real psql processes; B starts
# after a delay so the interleaving is deterministic. Output is captured per session.
set -u
export PGHOST="${PGHOST:-/tmp}" PGPORT="${PGPORT:-5433}" PGUSER="${PGUSER:-pgtest}"
DB=wallet_iso
HERE="$(dirname "$0")"
bash "$HERE/reset_db.sh" $DB >/dev/null 2>&1
psql -d $DB -q -f "$HERE/stampede_setup.sql"     # wallet 4 = 50000, wallet 5 = 0
reset_balances() { psql -d $DB -q -c "SET session_replication_role = replica; UPDATE accounts SET balance = 50000 WHERE id IN (4,5);"; }

run_case () {  # $1 title, $2 A script, $3 B script, $4 delay before B
  echo; echo "################ $1"; reset_balances
  psql -d $DB -a -q -f "$2" > /tmp/lab_A.out 2>&1 &
  pa=$!; sleep "$4"
  psql -d $DB -a -q -f "$3" > /tmp/lab_B.out 2>&1
  wait $pa
  echo "----- session A -----"; cat /tmp/lab_A.out
  echo "----- session B -----"; cat /tmp/lab_B.out
}

cat > /tmp/c1A.sql <<'S'
BEGIN;                                              -- default: READ COMMITTED
SELECT balance FROM accounts WHERE id = 4;          -- (1) first read
SELECT pg_sleep(2);                                 -- B updates + commits during this sleep
SELECT balance FROM accounts WHERE id = 4;          -- (2) second read
COMMIT;
S
cat > /tmp/c1B.sql <<'S'
UPDATE accounts SET balance = balance - 1000 WHERE id = 4;   -- autocommit
S
run_case "CASE 1: READ COMMITTED - does A see B's committed change mid-transaction?" /tmp/c1A.sql /tmp/c1B.sql 1

sed 's/BEGIN;  .*/BEGIN ISOLATION LEVEL REPEATABLE READ;/' /tmp/c1A.sql > /tmp/c2A.sql
run_case "CASE 2: REPEATABLE READ - same steps" /tmp/c2A.sql /tmp/c1B.sql 1

cat > /tmp/c2bA.sql <<'S'
BEGIN ISOLATION LEVEL REPEATABLE READ;
SELECT balance FROM accounts WHERE id = 4;          -- snapshot taken here
SELECT pg_sleep(2);                                 -- B commits an update to the same row
UPDATE accounts SET balance = balance - 1000 WHERE id = 4;   -- A tries to write the row B changed
COMMIT;
S
run_case "CASE 2b: REPEATABLE READ - A then WRITES the row B changed (why plain RR is not a lock)" /tmp/c2bA.sql /tmp/c1B.sql 1

cat > /tmp/c3A.sql <<'S'
BEGIN ISOLATION LEVEL SERIALIZABLE;
SELECT sum(balance) AS total_a_sees FROM accounts WHERE id IN (4,5);   -- A reads both wallets
SELECT pg_sleep(2);
UPDATE accounts SET balance = balance - 50000 WHERE id = 4;            -- ...and writes wallet 4 based on that read
COMMIT;
S
cat > /tmp/c3B.sql <<'S'
BEGIN ISOLATION LEVEL SERIALIZABLE;
SELECT sum(balance) AS total_b_sees FROM accounts WHERE id IN (4,5);   -- B reads both wallets
UPDATE accounts SET balance = balance - 50000 WHERE id = 5;            -- ...and writes wallet 5 based on that read
COMMIT;
S
run_case "CASE 3: SERIALIZABLE - write skew: each reads both wallets, each drains a different one" /tmp/c3A.sql /tmp/c3B.sql 1

cat > /tmp/c4A.sql <<'S'
BEGIN ISOLATION LEVEL REPEATABLE READ;
SELECT a.id, a.balance, u.name FROM accounts a JOIN users u ON u.id = a.user_id WHERE a.id = 4;   -- snapshot taken here (join of 2 tables)
SELECT pg_sleep(2);                                 -- B commits changes to BOTH tables
SELECT a.id, a.balance, u.name FROM accounts a JOIN users u ON u.id = a.user_id WHERE a.id = 4;
COMMIT;
S
cat > /tmp/c4B.sql <<'S'
BEGIN;
UPDATE accounts SET balance = balance - 1000 WHERE id = 4;
UPDATE users SET name = 'Asha (renamed)' WHERE id = 2;
COMMIT;
S
run_case "CASE 4: REPEATABLE READ with a JOIN across two tables" /tmp/c4A.sql /tmp/c4B.sql 1

cat > /tmp/c5A.sql <<'S'
BEGIN ISOLATION LEVEL REPEATABLE READ;
-- shell sleep (not a query): B commits BEFORE A's first query
\! sleep 2
SELECT balance FROM accounts WHERE id = 4;          -- snapshot is taken only now, so A sees B's change
SELECT pg_sleep(1);
SELECT balance FROM accounts WHERE id = 4;
COMMIT;
S
run_case "CASE 4b (gotcha): the REPEATABLE READ snapshot starts at the first query, not at BEGIN" /tmp/c5A.sql /tmp/c1B.sql 1
