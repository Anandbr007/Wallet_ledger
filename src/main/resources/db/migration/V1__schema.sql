-- 001_schema.sql : Payments-grade wallet ledger (PostgreSQL 15+)
-- Money is BIGINT paise. Every table has a system-generated BIGINT primary key.

-- ---------------------------------------------------------------------------
-- users: people we know. email/phone are data we do NOT control, so they are
-- unique-constrained but never used as primary keys.
-- ---------------------------------------------------------------------------
CREATE TABLE users (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name        TEXT        NOT NULL CHECK (length(btrim(name)) > 0),
    email       TEXT        NOT NULL,
    phone       TEXT        NOT NULL,
    kyc_status  TEXT        NOT NULL DEFAULT 'PENDING'
                CHECK (kyc_status IN ('PENDING', 'VERIFIED', 'REJECTED')),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX users_email_uq ON users (lower(email));
CREATE UNIQUE INDEX users_phone_uq ON users (phone);

-- ---------------------------------------------------------------------------
-- accounts: user wallets AND system accounts in ONE table, so ledger_entries
-- and transfers need a single foreign key target.
-- balance is a stored, derived value (credits - debits). It is updated in the
-- same transaction as the entries and verified every night.
-- ---------------------------------------------------------------------------
CREATE TABLE accounts (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    kind         TEXT        NOT NULL CHECK (kind IN ('USER_WALLET', 'SYSTEM')),
    user_id      BIGINT      REFERENCES users (id),
    label        TEXT        NOT NULL,
    system_code  TEXT        CHECK (system_code IN ('CASH_IN', 'CASH_OUT', 'FEE_REVENUE')),
    currency     CHAR(3)     NOT NULL DEFAULT 'INR' CHECK (currency = 'INR'),
    balance      BIGINT      NOT NULL DEFAULT 0,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT accounts_kind_shape CHECK (
        (kind = 'USER_WALLET' AND user_id IS NOT NULL AND system_code IS NULL) OR
        (kind = 'SYSTEM'      AND user_id IS NULL     AND system_code IS NOT NULL)
    ),
    -- Requirement 7: user wallets never go below zero. System accounts may.
    CONSTRAINT accounts_user_balance_non_negative CHECK (kind = 'SYSTEM' OR balance >= 0)
);
CREATE UNIQUE INDEX accounts_system_code_uq ON accounts (system_code) WHERE system_code IS NOT NULL;
CREATE UNIQUE INDEX accounts_user_label_uq  ON accounts (user_id, label) WHERE user_id IS NOT NULL;
CREATE INDEX accounts_user_idx ON accounts (user_id) WHERE user_id IS NOT NULL;

-- ---------------------------------------------------------------------------
-- transfers: the business event. from/to are denormalised from the entries so a
-- HELD transfer (which has no entries yet) still knows where the money goes,
-- and so fraud rules / Q&A can query the pair cheaply.
-- ---------------------------------------------------------------------------
CREATE TABLE transfers (
    id                    BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    type                  TEXT        NOT NULL
                          CHECK (type IN ('TOPUP', 'PEER', 'WITHDRAWAL', 'FEE', 'REVERSAL')),
    status                TEXT        NOT NULL
                          CHECK (status IN ('HELD', 'COMPLETED', 'REJECTED', 'REVERSED')),
    amount                BIGINT      NOT NULL CHECK (amount > 0),
    from_account_id       BIGINT      NOT NULL REFERENCES accounts (id),
    to_account_id         BIGINT      NOT NULL REFERENCES accounts (id),
    initiated_by          BIGINT      NOT NULL REFERENCES users (id),
    reverses_transfer_id  BIGINT      REFERENCES transfers (id),
    note                  TEXT        CHECK (length(note) <= 280),
    created_at            TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT transfers_distinct_accounts CHECK (from_account_id <> to_account_id),
    CONSTRAINT transfers_reversal_link CHECK ((type = 'REVERSAL') = (reverses_transfer_id IS NOT NULL))
);
-- A transfer can be reversed at most once.
CREATE UNIQUE INDEX transfers_one_reversal_uq ON transfers (reverses_transfer_id)
    WHERE reverses_transfer_id IS NOT NULL;
-- Fraud velocity / fan-out / drain rules and Q&A "sent" queries.
CREATE INDEX transfers_from_time_idx ON transfers (from_account_id, created_at DESC, id DESC);
-- "Received" queries.
CREATE INDEX transfers_to_time_idx   ON transfers (to_account_id, created_at DESC, id DESC);
-- New-recipient rule: have these two accounts transacted before?
CREATE INDEX transfers_pair_idx ON transfers (from_account_id, to_account_id) WHERE status = 'COMPLETED';
-- Admin queue of held transfers (tiny partial index).
CREATE INDEX transfers_held_idx ON transfers (created_at) WHERE status = 'HELD';

-- ---------------------------------------------------------------------------
-- ledger_entries: append-only. Positive amount + explicit direction (D/C).
-- ---------------------------------------------------------------------------
CREATE TABLE ledger_entries (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transfer_id BIGINT      NOT NULL REFERENCES transfers (id),
    account_id  BIGINT      NOT NULL REFERENCES accounts (id),
    direction   CHAR(1)     NOT NULL CHECK (direction IN ('D', 'C')),
    amount      BIGINT      NOT NULL CHECK (amount > 0),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
-- Statement: WHERE account_id = ? ORDER BY created_at DESC, id DESC
CREATE INDEX ledger_entries_account_time_idx ON ledger_entries (account_id, created_at DESC, id DESC);
-- Join back to the transfer, and per-transfer balance checks.
CREATE INDEX ledger_entries_transfer_idx ON ledger_entries (transfer_id);

-- Generic "this table is append-only" guard.
CREATE FUNCTION forbid_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only: % is not allowed', TG_TABLE_NAME, TG_OP
        USING ERRCODE = 'restrict_violation';
END $$;

CREATE TRIGGER ledger_entries_no_update_delete
    BEFORE UPDATE OR DELETE ON ledger_entries
    FOR EACH ROW EXECUTE FUNCTION forbid_mutation();
CREATE TRIGGER ledger_entries_no_truncate
    BEFORE TRUNCATE ON ledger_entries
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_mutation();

-- Requirement 5: debits = credits per transfer, checked at COMMIT time, so the
-- database refuses to commit an unbalanced transfer no matter which code wrote it.
CREATE FUNCTION ledger_check_balanced() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    d BIGINT;
    c BIGINT;
BEGIN
    SELECT COALESCE(SUM(amount) FILTER (WHERE direction = 'D'), 0),
           COALESCE(SUM(amount) FILTER (WHERE direction = 'C'), 0)
      INTO d, c
      FROM ledger_entries WHERE transfer_id = NEW.transfer_id;
    IF d <> c THEN
        RAISE EXCEPTION 'transfer % is unbalanced: debits=% credits=%', NEW.transfer_id, d, c
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END $$;

CREATE CONSTRAINT TRIGGER ledger_entries_balanced
    AFTER INSERT ON ledger_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger_check_balanced();

-- ---------------------------------------------------------------------------
-- Transfers: only `status` may change, and only along legal transitions.
-- ---------------------------------------------------------------------------
CREATE FUNCTION transfers_guard_update() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.id, NEW.type, NEW.amount, NEW.from_account_id, NEW.to_account_id,
        NEW.initiated_by, NEW.reverses_transfer_id, NEW.created_at, NEW.note)
       IS DISTINCT FROM
       (OLD.id, OLD.type, OLD.amount, OLD.from_account_id, OLD.to_account_id,
        OLD.initiated_by, OLD.reverses_transfer_id, OLD.created_at, OLD.note) THEN
        RAISE EXCEPTION 'transfers: only status may be updated' USING ERRCODE = 'restrict_violation';
    END IF;
    IF NEW.status <> OLD.status AND NOT (
        (OLD.status = 'HELD'      AND NEW.status IN ('COMPLETED', 'REJECTED')) OR
        (OLD.status = 'COMPLETED' AND NEW.status = 'REVERSED')
    ) THEN
        RAISE EXCEPTION 'illegal transfer status change % -> %', OLD.status, NEW.status
            USING ERRCODE = 'restrict_violation';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER transfers_guard BEFORE UPDATE ON transfers
    FOR EACH ROW EXECUTE FUNCTION transfers_guard_update();
CREATE TRIGGER transfers_no_delete BEFORE DELETE ON transfers
    FOR EACH ROW EXECUTE FUNCTION forbid_mutation();

-- ---------------------------------------------------------------------------
-- Requirement 13: audit log of every status change (who + when).
-- The app sets `app.actor` for the transaction: SELECT set_config('app.actor', 'user:5', true)
-- ---------------------------------------------------------------------------
CREATE TABLE transfer_status_audit (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transfer_id BIGINT      NOT NULL REFERENCES transfers (id),
    old_status  TEXT,
    new_status  TEXT        NOT NULL,
    changed_by  TEXT        NOT NULL,
    changed_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX transfer_status_audit_transfer_idx ON transfer_status_audit (transfer_id, id);
CREATE TRIGGER transfer_status_audit_append_only
    BEFORE UPDATE OR DELETE ON transfer_status_audit
    FOR EACH ROW EXECUTE FUNCTION forbid_mutation();

CREATE FUNCTION transfers_audit() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        INSERT INTO transfer_status_audit (transfer_id, old_status, new_status, changed_by)
        VALUES (NEW.id, NULL, NEW.status, COALESCE(NULLIF(current_setting('app.actor', true), ''), 'system'));
    ELSIF NEW.status IS DISTINCT FROM OLD.status THEN
        INSERT INTO transfer_status_audit (transfer_id, old_status, new_status, changed_by)
        VALUES (NEW.id, OLD.status, NEW.status, COALESCE(NULLIF(current_setting('app.actor', true), ''), 'system'));
    END IF;
    RETURN NULL;
END $$;

CREATE TRIGGER transfers_audit_trg AFTER INSERT OR UPDATE ON transfers
    FOR EACH ROW EXECUTE FUNCTION transfers_audit();

-- ---------------------------------------------------------------------------
-- Idempotency (Milestone 3). Unique per user.
-- ---------------------------------------------------------------------------
CREATE TABLE idempotency_keys (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id        BIGINT      NOT NULL REFERENCES users (id),
    key            UUID        NOT NULL,
    request_hash   CHAR(64)    NOT NULL,
    status         TEXT        NOT NULL CHECK (status IN ('IN_PROGRESS', 'COMPLETED')),
    response_code  INT,
    response_body  JSONB,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT idempotency_keys_user_key_uq UNIQUE (user_id, key)
);
CREATE INDEX idempotency_keys_created_idx ON idempotency_keys (created_at);

-- ---------------------------------------------------------------------------
-- Fraud rules (Milestone 5): thresholds live in the database, not in code.
-- ---------------------------------------------------------------------------
CREATE TABLE risk_rules (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    code         TEXT    NOT NULL UNIQUE,
    description  TEXT    NOT NULL,
    action       TEXT    NOT NULL CHECK (action IN ('HOLD', 'FLAG')),
    params       JSONB   NOT NULL DEFAULT '{}',
    enabled      BOOLEAN NOT NULL DEFAULT TRUE
);

CREATE TABLE risk_flags (
    id               BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transfer_id      BIGINT      NOT NULL REFERENCES transfers (id),
    rule_code        TEXT        NOT NULL,
    action           TEXT        NOT NULL CHECK (action IN ('HOLD', 'FLAG')),
    detail           JSONB       NOT NULL DEFAULT '{}',
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    llm_explanation  TEXT,
    llm_label        TEXT        CHECK (llm_label IN ('likely_ok', 'review', 'likely_fraud')),
    explained_at     TIMESTAMPTZ
);
CREATE INDEX risk_flags_transfer_idx ON risk_flags (transfer_id);
CREATE INDEX risk_flags_unexplained_idx ON risk_flags (created_at) WHERE explained_at IS NULL;

-- ---------------------------------------------------------------------------
-- Reconciliation (Milestone 4)
-- ---------------------------------------------------------------------------
CREATE TABLE job_locks (
    job_name         TEXT PRIMARY KEY,
    last_started_at  TIMESTAMPTZ
);

CREATE TABLE reconciliation_runs (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    started_at      TIMESTAMPTZ NOT NULL,
    finished_at     TIMESTAMPTZ,                 -- NULL while RUNNING
    status          TEXT        NOT NULL CHECK (status IN ('RUNNING', 'OK', 'ISSUES_FOUND', 'FAILED', 'SKIPPED')),
    triggered_by    TEXT        NOT NULL,
    checks_run      INT         NOT NULL DEFAULT 0,
    problems_found  INT         NOT NULL DEFAULT 0,  -- root-cause problems
    issues_total    INT         NOT NULL DEFAULT 0,  -- every mismatching row, incl. knock-on effects
    error           TEXT
);

CREATE TABLE reconciliation_issues (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    run_id       BIGINT  NOT NULL REFERENCES reconciliation_runs (id),
    check_name   TEXT    NOT NULL,
    entity_type  TEXT    NOT NULL CHECK (entity_type IN ('GLOBAL', 'TRANSFER', 'ACCOUNT', 'ENTRY')),
    entity_id    BIGINT,
    expected     BIGINT,
    actual       BIGINT,
    is_root      BOOLEAN NOT NULL,
    detail       TEXT
);
CREATE INDEX reconciliation_issues_run_idx ON reconciliation_issues (run_id);
