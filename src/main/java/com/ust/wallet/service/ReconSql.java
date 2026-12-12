package com.ust.wallet.service;

/**
 * The five nightly reconciliation checks, each one a plain SQL query (verified against PostgreSQL 16, see README).
 * Every query returns rows of (entity_id, expected, actual). Zero rows = check passed.
 * Convention: balance = SUM(credits) - SUM(debits).
 */
public final class ReconSql {
    private ReconSql() {}

    /** 1. Everything balances: total debits == total credits. One row only when they differ. */
    public static final String TOTALS = """
            SELECT NULL::bigint AS entity_id,
                   COALESCE(SUM(amount) FILTER (WHERE direction = 'D'), 0) AS expected,
                   COALESCE(SUM(amount) FILTER (WHERE direction = 'C'), 0) AS actual
            FROM ledger_entries
            HAVING COALESCE(SUM(amount) FILTER (WHERE direction = 'D'), 0)
                <> COALESCE(SUM(amount) FILTER (WHERE direction = 'C'), 0)""";

    /** 2. Every transfer balances. expected = debits, actual = credits. */
    public static final String TRANSFER_BALANCE = """
            SELECT transfer_id AS entity_id,
                   COALESCE(SUM(amount) FILTER (WHERE direction = 'D'), 0) AS expected,
                   COALESCE(SUM(amount) FILTER (WHERE direction = 'C'), 0) AS actual
            FROM ledger_entries
            GROUP BY transfer_id
            HAVING COALESCE(SUM(amount) FILTER (WHERE direction = 'D'), 0)
                <> COALESCE(SUM(amount) FILTER (WHERE direction = 'C'), 0)""";

    /** 3. Stored balance == balance computed from entries. expected = computed, actual = stored. */
    public static final String STORED_BALANCE = """
            SELECT a.id AS entity_id, COALESCE(l.net, 0) AS expected, a.balance AS actual
            FROM accounts a
            LEFT JOIN (SELECT account_id, SUM(CASE direction WHEN 'C' THEN amount ELSE -amount END) AS net
                       FROM ledger_entries GROUP BY account_id) l ON l.account_id = a.id
            WHERE a.balance <> COALESCE(l.net, 0)""";

    /** 4. No user wallet is below zero when computed from entries. expected = 0, actual = computed. */
    public static final String OVERDRAFT = """
            SELECT a.id AS entity_id, 0::bigint AS expected, l.net AS actual
            FROM accounts a
            JOIN (SELECT account_id, SUM(CASE direction WHEN 'C' THEN amount ELSE -amount END) AS net
                  FROM ledger_entries GROUP BY account_id) l ON l.account_id = a.id
            WHERE a.kind = 'USER_WALLET' AND l.net < 0""";

    /**
     * 5a. COMPLETED/REVERSED transfers must have at least one entry; HELD/REJECTED transfers must have none (no money
     * moves until release). Partially missing entries are caught by check 2.
     */
    public static final String ORPHAN_TRANSFERS = """
            SELECT t.id AS entity_id,
                   CASE WHEN t.status IN ('COMPLETED', 'REVERSED') THEN 1 ELSE 0 END AS expected,
                   COUNT(e.id) AS actual
            FROM transfers t
            LEFT JOIN ledger_entries e ON e.transfer_id = t.id
            GROUP BY t.id, t.status
            HAVING (t.status IN ('COMPLETED', 'REVERSED') AND COUNT(e.id) = 0)
                OR (t.status IN ('HELD', 'REJECTED') AND COUNT(e.id) > 0)""";

    /** 5b. Entries whose transfer does not exist (the FK normally makes this impossible). */
    public static final String ORPHAN_ENTRIES = """
            SELECT e.id AS entity_id, 1 AS expected, 0 AS actual
            FROM ledger_entries e
            LEFT JOIN transfers t ON t.id = e.transfer_id
            WHERE t.id IS NULL""";

    /**
     * Accounts involved in any of the given (unbalanced) transfers, using the entries that remain AND the transfer's own
     * from/to columns, so an account whose entry was deleted is still found. Marks knock-on mismatches as not root causes.
     */
    public static final String ACCOUNTS_TOUCHED_BY = """
            SELECT account_id FROM ledger_entries WHERE transfer_id IN (:ids)
            UNION SELECT from_account_id FROM transfers WHERE id IN (:ids)
            UNION SELECT to_account_id   FROM transfers WHERE id IN (:ids)""";
}
