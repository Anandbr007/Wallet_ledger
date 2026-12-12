-- seed.sql : deterministic bulk seed, pure SQL so it is fast (100k transfers in seconds).
-- Placeholders :n_users :n_transfers are substituted by scripts/seed.py (or `psql -v`).
-- Layout: 2 wallets per user. First, every wallet is topped up generously (oldest rows),
-- then ~92% peer transfers and ~8% withdrawals spread over the last 90 days.
-- Balances can never go negative: every wallet gets Rs 5,00,000 up front and sends at
-- most Rs 500 per transfer.

SELECT setseed(0.42);
SELECT set_config('app.actor', 'seed', false);

CREATE TEMP TABLE seed_names (n INT, first TEXT, last TEXT);
INSERT INTO seed_names
SELECT g, (ARRAY['Asha','Rahul','Priya','Vikram','Neha','Arjun','Sneha','Karthik','Divya','Rohan','Meera','Aditya','Kavya','Sanjay','Pooja','Manoj','Anita','Suresh','Lakshmi','Deepak'])[1 + (g % 20)],
       (ARRAY['Sharma','Iyer','Nair','Patel','Reddy','Singh','Menon','Gupta','Das','Rao','Kumar','Joshi','Verma'])[1 + ((g / 20) % 13)]
FROM generate_series(1, :n_users) g;

INSERT INTO users (name, email, phone, kyc_status)
SELECT first || ' ' || last, 'user' || n || '@example.com', '+91' || (9000000000 + n),
       CASE WHEN n % 50 = 0 THEN 'PENDING' ELSE 'VERIFIED' END
FROM seed_names ORDER BY n;

INSERT INTO accounts (kind, user_id, label)
SELECT 'USER_WALLET', u.id, l.label
FROM users u CROSS JOIN (VALUES ('main'), ('savings')) AS l(label)
WHERE u.email LIKE 'user%@example.com'
ORDER BY u.id, l.label;

-- Wallet ids as a numbered list so we can pick random wallets by index.
CREATE TEMP TABLE seed_wallets AS
SELECT row_number() OVER (ORDER BY id) AS idx, id FROM accounts WHERE kind = 'USER_WALLET';
CREATE UNIQUE INDEX ON seed_wallets (idx);

CREATE TEMP TABLE seed_tx AS
WITH params AS (SELECT (SELECT count(*) FROM seed_wallets) AS w),
n_tx AS (SELECT g AS n FROM generate_series(1, :n_transfers) g),
base AS (
  SELECT n, (SELECT w FROM params) AS w,
         CASE WHEN n <= (SELECT w FROM params) THEN 'TOPUP'
              WHEN random() < 0.08 THEN 'WITHDRAWAL' ELSE 'PEER' END AS type
  FROM n_tx
)
SELECT n, type,
       CASE type WHEN 'TOPUP' THEN n ELSE 1 + floor(random() * w)::int END AS from_idx,
       w,
       CASE type WHEN 'TOPUP' THEN 50000000
                 WHEN 'WITHDRAWAL' THEN 10000 + floor(random() * 190000)::bigint
                 ELSE 100 + floor(random() * 49900)::bigint END AS amount,
       CASE WHEN type = 'TOPUP'
            THEN now() - interval '90 days' + (n * interval '1 second' / 1000)
            ELSE now() - interval '89 days' + (random() * interval '89 days') END AS ts
FROM base;

-- A peer transfer's recipient: any wallet except the sender.
ALTER TABLE seed_tx ADD COLUMN to_idx INT;
UPDATE seed_tx SET to_idx = 1 + ((from_idx - 1 + 1 + floor(random() * (w - 1))::int) % w) WHERE type = 'PEER';

CREATE TEMP TABLE seed_resolved AS
SELECT s.n, s.type, s.amount, s.ts,
       CASE s.type WHEN 'TOPUP' THEN (SELECT id FROM accounts WHERE system_code = 'CASH_IN')
                   ELSE fw.id END AS from_id,
       CASE s.type WHEN 'TOPUP' THEN fw.id
                   WHEN 'WITHDRAWAL' THEN (SELECT id FROM accounts WHERE system_code = 'CASH_OUT')
                   ELSE tw.id END AS to_id,
       fw.id AS wallet_id
FROM seed_tx s
JOIN seed_wallets fw ON fw.idx = s.from_idx
LEFT JOIN seed_wallets tw ON tw.idx = s.to_idx;

-- note carries 'seed:<n>' only so we can join the generated ids back; cleared afterwards is not
-- possible (transfers are immutable), so it stays as a harmless marker.
INSERT INTO transfers (type, status, amount, from_account_id, to_account_id, initiated_by, note, created_at)
SELECT r.type, 'COMPLETED', r.amount, r.from_id, r.to_id,
       (SELECT user_id FROM accounts WHERE id = r.wallet_id), 'seed:' || r.n, r.ts
FROM seed_resolved r ORDER BY r.n;

INSERT INTO ledger_entries (transfer_id, account_id, direction, amount, created_at)
SELECT t.id, r.from_id, 'D', r.amount, r.ts FROM seed_resolved r JOIN transfers t ON t.note = 'seed:' || r.n
UNION ALL
SELECT t.id, r.to_id,   'C', r.amount, r.ts FROM seed_resolved r JOIN transfers t ON t.note = 'seed:' || r.n;

-- Stored balances = credits - debits.
UPDATE accounts a SET balance = l.net
FROM (SELECT account_id, SUM(CASE direction WHEN 'C' THEN amount ELSE -amount END) AS net
      FROM ledger_entries GROUP BY account_id) l
WHERE a.id = l.account_id;

ANALYZE;
SELECT (SELECT count(*) FROM users) AS users, (SELECT count(*) FROM accounts WHERE kind='USER_WALLET') AS wallets,
       (SELECT count(*) FROM transfers) AS transfers, (SELECT count(*) FROM ledger_entries) AS entries;
