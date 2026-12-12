SELECT (SELECT count(*) FROM transfers WHERE type='PEER') AS peer_transfers_committed,
       (SELECT balance FROM accounts WHERE id=4) AS wallet_a_stored_balance,
       (SELECT COALESCE(SUM(CASE direction WHEN 'C' THEN amount ELSE -amount END),0) FROM ledger_entries WHERE account_id=4) AS wallet_a_computed_from_ledger,
       (SELECT SUM(amount) FILTER (WHERE direction='D') FROM ledger_entries) AS total_debits,
       (SELECT SUM(amount) FILTER (WHERE direction='C') FROM ledger_entries) AS total_credits;
