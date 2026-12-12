-- 002_reference_data.sql : rows the platform needs before the first request.

-- A platform "admin" user. It owns no wallets; it only scopes idempotency keys
-- and audit trails for admin API calls. It is the first user, so id = 1.
INSERT INTO users (name, email, phone, kyc_status)
VALUES ('Platform Admin', 'admin@platform.local', '+910000000000', 'VERIFIED');

-- System accounts (requirement 3). They belong to no user and may go negative.
INSERT INTO accounts (kind, label, system_code) VALUES
    ('SYSTEM', 'Cash-in (top-ups)',        'CASH_IN'),
    ('SYSTEM', 'Cash-out (withdrawals)',   'CASH_OUT'),
    ('SYSTEM', 'Fee revenue',              'FEE_REVENUE');

-- Fraud rules. Amounts in paise. Tune with UPDATE; no deploy needed.
INSERT INTO risk_rules (code, description, action, params) VALUES
    ('VELOCITY',
     'More than max_count outgoing transfers from one wallet in window_minutes',
     'HOLD', '{"max_count": 5, "window_minutes": 10}'),
    ('AMOUNT_SPIKE',
     'Amount is over multiplier times the wallet''s average outgoing transfer of the last window_days days',
     'HOLD', '{"multiplier": 5, "window_days": 30}'),
    ('NEW_RECIPIENT_LARGE',
     'First transfer to this recipient, above min_paise (allowed, but flagged)',
     'FLAG', '{"min_paise": 1000000}');                                       -- above Rs 10,000

INSERT INTO job_locks (job_name) VALUES ('reconciliation');
