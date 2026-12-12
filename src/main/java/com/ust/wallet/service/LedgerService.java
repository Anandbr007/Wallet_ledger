package com.ust.wallet.service;

import com.ust.wallet.config.AppProperties;
import com.ust.wallet.web.ApiException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The money path. Everything that moves money lives in this class, in plain SQL.
 *
 * Isolation level: READ COMMITTED (the Postgres default) + explicit row locks.
 * Every method here runs inside ONE transaction opened by IdempotencyService:
 *
 *   BEGIN
 *     1. authorise (unlocked read of an immutable column: the wallet's owner)
 *     2. SELECT ... FOR UPDATE on every account involved, in ASCENDING account_id order
 *     3. re-read the balance FROM THE LOCKED ROW and reject if there isn't enough money
 *     4. evaluate fraud rules (may turn the transfer into HELD: no money moves)
 *     5. INSERT transfer, INSERT balanced ledger entries, UPDATE stored balances
 *   COMMIT   (the deferred trigger ledger_entries_balanced re-checks debits = credits here)
 *
 * Why this is enough: while we hold FOR UPDATE on an account row, no other transaction can lock or modify it, so
 * steps 3 and 5 see and change the same value. A transaction that waited for the lock gets the NEWEST committed
 * version of the row (READ COMMITTED re-evaluates the row after the wait), so the balance checked in step 3 is current.
 */
@Service
public class LedgerService {

    record Acct(long id, String kind, Long userId, String systemCode, long balance) {}

    record TransferRow(long id, String type, String status, long amount, long fromAccountId, long toAccountId,
                       long initiatedBy, String note, OffsetDateTime createdAt) {}

    /** One ledger line: direction is "D" or "C". */
    record Line(long accountId, String direction, long amount) {}

    private static final String TRANSFER_COLS =
            "id, type, status, amount, from_account_id, to_account_id, initiated_by, note, created_at";

    private final JdbcClient jdbc;
    private final FraudService fraud;
    private final AppProperties props;
    private final ConcurrentHashMap<String, Long> systemIds = new ConcurrentHashMap<>();

    public LedgerService(JdbcClient jdbc, FraudService fraud, AppProperties props) {
        this.jdbc = jdbc;
        this.fraud = fraud;
        this.props = props;
    }

    // ------------------------------------------------------------------ helpers
    private long systemAccountId(String code) {
        return systemIds.computeIfAbsent(code, c ->
                jdbc.sql("SELECT id FROM accounts WHERE system_code = :c").param("c", c).query(Long.class).single());
    }

    /** Tell the audit trigger who is changing transfer status in this transaction. */
    private void setActor(String actor) {
        jdbc.sql("SELECT set_config('app.actor', :a, true)").param("a", actor).query(String.class).single();
    }

    /** Unlocked read: owner/kind of an account never change after creation, so no lock is needed. */
    private void requireWalletOwner(long walletId, long userId) {
        var row = jdbc.sql("SELECT user_id, kind FROM accounts WHERE id = :id").param("id", walletId)
                .query((rs, i) -> new Object[]{rs.getObject("user_id", Long.class), rs.getString("kind")}).optional();
        if (row.isEmpty() || !"USER_WALLET".equals(row.get()[1])) throw ApiException.notFound("wallet");
        if (!Long.valueOf(userId).equals(row.get()[0])) throw ApiException.forbidden("this wallet does not belong to you");
    }

    /**
     * Lock account rows FOR UPDATE, one by one, in ascending id order. A fixed global order means two transfers can
     * never wait on each other in a cycle (no deadlock).
     */
    private Map<Long, Acct> lockAccounts(List<Long> accountIds) {
        Map<Long, Acct> locked = new LinkedHashMap<>();
        for (long id : new TreeSet<>(accountIds)) {
            Acct a = jdbc.sql("SELECT id, kind, user_id, system_code, balance FROM accounts WHERE id = :id FOR UPDATE")
                    .param("id", id)
                    .query((rs, i) -> new Acct(rs.getLong("id"), rs.getString("kind"), rs.getObject("user_id", Long.class),
                            rs.getString("system_code"), rs.getLong("balance")))
                    .optional().orElseThrow(() -> ApiException.notFound("account " + id));
            locked.put(id, a);
        }
        return locked;
    }

    private TransferRow insertTransfer(String type, String status, long amount, long fromId, long toId, long initiatedBy,
                                       String note, Long reverses) {
        return jdbc.sql("""
                INSERT INTO transfers (type, status, amount, from_account_id, to_account_id, initiated_by, note, reverses_transfer_id)
                VALUES (:type, :status, :amount, :f, :t, :by, :note, :rev)
                """ + "RETURNING " + TRANSFER_COLS)
                .param("type", type).param("status", status).param("amount", amount).param("f", fromId).param("t", toId)
                .param("by", initiatedBy).param("note", note, Types.VARCHAR).param("rev", reverses, Types.BIGINT)
                .query(LedgerService::mapTransfer).single();
    }

    private static TransferRow mapTransfer(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new TransferRow(rs.getLong("id"), rs.getString("type"), rs.getString("status"), rs.getLong("amount"),
                rs.getLong("from_account_id"), rs.getLong("to_account_id"), rs.getLong("initiated_by"),
                rs.getString("note"), rs.getObject("created_at", OffsetDateTime.class));
    }

    /** Double entry: debits must equal credits, and a transfer has at least two lines. */
    private void postEntries(long transferId, List<Line> lines) {
        long debits = lines.stream().filter(l -> l.direction().equals("D")).mapToLong(Line::amount).sum();
        long credits = lines.stream().filter(l -> l.direction().equals("C")).mapToLong(Line::amount).sum();
        if (debits != credits || lines.size() < 2) {
            throw new IllegalStateException("unbalanced entries: debits=" + debits + " credits=" + credits);   // a bug, not a user error
        }
        for (Line l : lines) {
            jdbc.sql("INSERT INTO ledger_entries (transfer_id, account_id, direction, amount) VALUES (:t, :a, :d, :m)")
                    .param("t", transferId).param("a", l.accountId()).param("d", l.direction()).param("m", l.amount())
                    .update();
        }
    }

    /** Update stored balances from the entries just written (balance = credits - debits). The CHECK constraint is the last line of defence. */
    private void applyBalances(long transferId) {
        try {
            jdbc.sql("""
                    UPDATE accounts a SET balance = a.balance + d.delta
                    FROM (SELECT account_id, SUM(CASE direction WHEN 'C' THEN amount ELSE -amount END) AS delta
                          FROM ledger_entries WHERE transfer_id = :t GROUP BY account_id) d
                    WHERE a.id = d.account_id""")
                    .param("t", transferId).update();
        } catch (DataIntegrityViolationException e) {
            if ("accounts_user_balance_non_negative".equals(PgErrors.constraint(e))) throw ApiException.insufficientFunds();
            throw e;
        }
    }

    private Map<String, Object> dto(TransferRow t, List<FraudService.Hit> flags) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("transfer_id", t.id());
        m.put("type", t.type());
        m.put("status", t.status());
        m.put("amount", t.amount());
        m.put("from_account_id", t.fromAccountId());
        m.put("to_account_id", t.toAccountId());
        m.put("note", t.note());
        m.put("created_at", t.createdAt().toString());
        if (flags != null && !flags.isEmpty()) {
            List<Map<String, Object>> fl = new ArrayList<>();
            for (var h : flags) fl.add(Map.of("rule", h.ruleCode(), "action", h.action()));
            m.put("risk_flags", fl);
        }
        return m;
    }

    private static int statusCode(TransferRow t) {
        return "HELD".equals(t.status()) ? 202 : 201;
    }

    private static List<Line> entriesFor(String type, long fromId, long toId, long amount, long fee, Long feeAccount) {
        if ("WITHDRAWAL".equals(type) && fee > 0) {
            // the wallet pays amount + fee; cash-out receives the amount; fee revenue receives the fee
            return List.of(new Line(fromId, "D", amount + fee), new Line(toId, "C", amount), new Line(feeAccount, "C", fee));
        }
        return List.of(new Line(fromId, "D", amount), new Line(toId, "C", amount));
    }

    // ------------------------------------------------------------------ operations
    public Result topup(long userId, long walletId, long amount, String note) {
        setActor("user:" + userId);
        requireWalletOwner(walletId, userId);
        long cashIn = systemAccountId("CASH_IN");
        lockAccounts(List.of(cashIn, walletId));
        TransferRow t = insertTransfer("TOPUP", "COMPLETED", amount, cashIn, walletId, userId, note, null);
        postEntries(t.id(), List.of(new Line(cashIn, "D", amount), new Line(walletId, "C", amount)));
        applyBalances(t.id());
        return new Result(201, dto(t, null));
    }

    public Result peerTransfer(long userId, long fromWalletId, long toWalletId, long amount, String note) {
        if (fromWalletId == toWalletId) throw ApiException.validation("from_wallet_id and to_wallet_id must differ");
        setActor("user:" + userId);
        requireWalletOwner(fromWalletId, userId);

        Map<Long, Acct> locked = lockAccounts(List.of(fromWalletId, toWalletId));            // step 2
        Acct src = locked.get(fromWalletId), dst = locked.get(toWalletId);
        if (!"USER_WALLET".equals(dst.kind())) throw ApiException.notFound("recipient wallet");
        if (src.balance() < amount) throw ApiException.insufficientFunds();                  // step 3 (row is locked)

        var hits = fraud.evaluate("PEER", fromWalletId, toWalletId, amount, src.balance());   // step 4
        boolean held = hits.stream().anyMatch(h -> h.action().equals("HOLD"));
        TransferRow t = insertTransfer("PEER", held ? "HELD" : "COMPLETED", amount, fromWalletId, toWalletId, userId, note, null);
        fraud.record(t.id(), hits);
        if (!held) {                                                                          // step 5
            postEntries(t.id(), entriesFor("PEER", fromWalletId, toWalletId, amount, 0, null));
            applyBalances(t.id());
        }
        return new Result(statusCode(t), dto(t, hits));
    }

    public Result withdraw(long userId, long walletId, long amount, String note) {
        setActor("user:" + userId);
        requireWalletOwner(walletId, userId);
        long fee = props.withdrawalFeePaise();
        long cashOut = systemAccountId("CASH_OUT");
        Long feeAccount = fee > 0 ? systemAccountId("FEE_REVENUE") : null;

        List<Long> ids = new ArrayList<>(List.of(walletId, cashOut));
        if (feeAccount != null) ids.add(feeAccount);
        Acct src = lockAccounts(ids).get(walletId);
        if (src.balance() < amount + fee) throw ApiException.insufficientFunds();

        var hits = fraud.evaluate("WITHDRAWAL", walletId, cashOut, amount, src.balance());
        boolean held = hits.stream().anyMatch(h -> h.action().equals("HOLD"));
        TransferRow t = insertTransfer("WITHDRAWAL", held ? "HELD" : "COMPLETED", amount, walletId, cashOut, userId, note, null);
        fraud.record(t.id(), hits);
        if (!held) {
            postEntries(t.id(), entriesFor("WITHDRAWAL", walletId, cashOut, amount, fee, feeAccount));
            applyBalances(t.id());
        }
        return new Result(statusCode(t), dto(t, hits));
    }

    // ------------------------------------------------------------------ admin operations
    private TransferRow lockTransfer(long transferId) {
        return jdbc.sql("SELECT " + TRANSFER_COLS + " FROM transfers WHERE id = :id FOR UPDATE")
                .param("id", transferId).query(LedgerService::mapTransfer).optional()
                .orElseThrow(() -> ApiException.notFound("transfer"));
    }

    /** An admin approves a HELD transfer: only now does money move. The balance is re-checked, because the sender
     *  may have spent the money while the transfer waited for review. */
    public Result releaseHeld(long adminId, long transferId) {
        setActor("admin:" + adminId);
        TransferRow t = lockTransfer(transferId);
        if (!"HELD".equals(t.status())) throw ApiException.invalidState("transfer is " + t.status() + ", only HELD transfers can be released");

        long fee = "WITHDRAWAL".equals(t.type()) ? props.withdrawalFeePaise() : 0;
        Long feeAccount = fee > 0 ? systemAccountId("FEE_REVENUE") : null;
        List<Long> ids = new ArrayList<>(List.of(t.fromAccountId(), t.toAccountId()));
        if (feeAccount != null) ids.add(feeAccount);
        Map<Long, Acct> locked = lockAccounts(ids);
        if (locked.get(t.fromAccountId()).balance() < t.amount() + fee) throw ApiException.insufficientFundsConflict();

        postEntries(t.id(), entriesFor(t.type(), t.fromAccountId(), t.toAccountId(), t.amount(), fee, feeAccount));
        applyBalances(t.id());
        jdbc.sql("UPDATE transfers SET status = 'COMPLETED' WHERE id = :id").param("id", t.id()).update();
        return new Result(200, dto(new TransferRow(t.id(), t.type(), "COMPLETED", t.amount(), t.fromAccountId(), t.toAccountId(),
                t.initiatedBy(), t.note(), t.createdAt()), null));
    }

    public Result rejectHeld(long adminId, long transferId) {
        setActor("admin:" + adminId);
        TransferRow t = lockTransfer(transferId);
        if (!"HELD".equals(t.status())) throw ApiException.invalidState("transfer is " + t.status() + ", only HELD transfers can be rejected");
        jdbc.sql("UPDATE transfers SET status = 'REJECTED' WHERE id = :id").param("id", t.id()).update();
        return new Result(200, dto(new TransferRow(t.id(), t.type(), "REJECTED", t.amount(), t.fromAccountId(), t.toAccountId(),
                t.initiatedBy(), t.note(), t.createdAt()), null));
    }

    /** Requirement 6: entries are never edited. A mistake is fixed by a NEW transfer of type REVERSAL whose entries
     *  mirror the original with directions swapped. */
    public Result reverse(long adminId, long transferId, String note) {
        setActor("admin:" + adminId);
        TransferRow t = lockTransfer(transferId);
        if (!"COMPLETED".equals(t.status()) || "REVERSAL".equals(t.type())) {
            throw ApiException.invalidState("only COMPLETED, non-reversal transfers can be reversed");
        }
        List<Line> original = jdbc.sql("SELECT account_id, direction, amount FROM ledger_entries WHERE transfer_id = :t ORDER BY id")
                .param("t", t.id())
                .query((rs, i) -> new Line(rs.getLong("account_id"), rs.getString("direction").trim(), rs.getLong("amount"))).list();
        lockAccounts(original.stream().map(Line::accountId).toList());

        TransferRow rev = insertTransfer("REVERSAL", "COMPLETED", t.amount(), t.toAccountId(), t.fromAccountId(), adminId, note, t.id());
        postEntries(rev.id(), original.stream().map(l -> new Line(l.accountId(), l.direction().equals("D") ? "C" : "D", l.amount())).toList());
        try {
            applyBalances(rev.id());
        } catch (ApiException e) {   // the recipient already spent the money: a conflict, not a bad request
            if ("INSUFFICIENT_FUNDS".equals(e.code())) throw ApiException.insufficientFundsConflict();
            throw e;
        }
        jdbc.sql("UPDATE transfers SET status = 'REVERSED' WHERE id = :id").param("id", t.id()).update();

        Map<String, Object> out = dto(rev, null);
        out.put("reverses_transfer_id", t.id());
        return new Result(201, out);
    }
}
