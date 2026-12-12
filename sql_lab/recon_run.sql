-- Mirror of the five checks in app/reconciliation.py, for running by hand in psql.
\echo === CHECK_TOTALS
SELECT NULL::bigint AS entity_id,
       COALESCE(SUM(amount) FILTER (WHERE direction = 'D'), 0) AS expected,
       COALESCE(SUM(amount) FILTER (WHERE direction = 'C'), 0) AS actual
FROM ledger_entries
HAVING COALESCE(SUM(amount) FILTER (WHERE direction = 'D'), 0)
    <> COALESCE(SUM(amount) FILTER (WHERE direction = 'C'), 0);
\echo === CHECK_TRANSFER_BALANCE
SELECT transfer_id AS entity_id,
       COALESCE(SUM(amount) FILTER (WHERE direction = 'D'), 0) AS expected,
       COALESCE(SUM(amount) FILTER (WHERE direction = 'C'), 0) AS actual
FROM ledger_entries
GROUP BY transfer_id
HAVING COALESCE(SUM(amount) FILTER (WHERE direction = 'D'), 0)
    <> COALESCE(SUM(amount) FILTER (WHERE direction = 'C'), 0);
\echo === CHECK_STORED_BALANCE
SELECT a.id AS entity_id, COALESCE(l.net, 0) AS expected, a.balance AS actual
FROM accounts a
LEFT JOIN (SELECT account_id,
                  SUM(CASE direction WHEN 'C' THEN amount ELSE -amount END) AS net
           FROM ledger_entries GROUP BY account_id) l ON l.account_id = a.id
WHERE a.balance <> COALESCE(l.net, 0);
\echo === CHECK_OVERDRAFT
SELECT a.id AS entity_id, 0::bigint AS expected, l.net AS actual
FROM accounts a
JOIN (SELECT account_id,
             SUM(CASE direction WHEN 'C' THEN amount ELSE -amount END) AS net
      FROM ledger_entries GROUP BY account_id) l ON l.account_id = a.id
WHERE a.kind = 'USER_WALLET' AND l.net < 0;
\echo === CHECK_ORPHAN_TRANSFERS
SELECT t.id AS entity_id,
       CASE WHEN t.status IN ('COMPLETED', 'REVERSED') THEN 1 ELSE 0 END AS expected,
       COUNT(e.id) AS actual
FROM transfers t
LEFT JOIN ledger_entries e ON e.transfer_id = t.id
GROUP BY t.id, t.status
HAVING (t.status IN ('COMPLETED', 'REVERSED') AND COUNT(e.id) = 0)
    OR (t.status IN ('HELD', 'REJECTED') AND COUNT(e.id) > 0);
\echo === CHECK_ORPHAN_ENTRIES
SELECT e.id AS entity_id, 1 AS expected, 0 AS actual
FROM ledger_entries e
LEFT JOIN transfers t ON t.id = e.transfer_id
WHERE t.id IS NULL;
