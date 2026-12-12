package com.ust.wallet.service;

import com.ust.wallet.web.ApiException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Balance and statement (requirement 9). Newest first; offset or cursor (keyset) pagination. */
@Service
public class StatementService {

    private static final String STATEMENT_SQL = """
            SELECT e.id AS entry_id, e.transfer_id, e.direction, e.amount, e.created_at,
                   t.type, t.status, t.note,
                   ca.id AS counterparty_account_id, COALESCE(cu.name, ca.label) AS counterparty
            FROM ledger_entries e
            JOIN transfers t  ON t.id = e.transfer_id
            JOIN accounts  ca ON ca.id = CASE WHEN t.from_account_id = e.account_id THEN t.to_account_id ELSE t.from_account_id END
            LEFT JOIN users cu ON cu.id = ca.user_id
            WHERE e.account_id = :wallet
              %s
            ORDER BY e.created_at DESC, e.id DESC
            LIMIT :limit OFFSET :offset
            """;
    private static final String CURSOR_CLAUSE = "AND (e.created_at, e.id) < (:c_ts, :c_id)";

    private final JdbcClient jdbc;

    public StatementService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private record Wallet(long id, Long userId, String kind, long balance, String currency) {}

    private Wallet ownedWallet(long walletId, long userId) {
        Wallet w = jdbc.sql("SELECT id, user_id, kind, balance, currency FROM accounts WHERE id = :id").param("id", walletId)
                .query((rs, i) -> new Wallet(rs.getLong("id"), rs.getObject("user_id", Long.class), rs.getString("kind"),
                        rs.getLong("balance"), rs.getString("currency")))
                .optional().orElseThrow(() -> ApiException.notFound("wallet"));
        if (!"USER_WALLET".equals(w.kind())) throw ApiException.notFound("wallet");
        if (!Long.valueOf(userId).equals(w.userId())) throw ApiException.forbidden("this wallet does not belong to you");
        return w;
    }

    public Map<String, Object> balance(long walletId, long userId) {
        Wallet w = ownedWallet(walletId, userId);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("wallet_id", w.id());
        m.put("balance", w.balance());
        m.put("currency", w.currency());
        return m;
    }

    public Map<String, Object> statement(long walletId, long userId, int limit, int offset, String cursor) {
        ownedWallet(walletId, userId);
        if (limit < 1 || limit > 200) throw ApiException.validation("limit must be between 1 and 200");
        if (offset < 0) throw ApiException.validation("offset must be >= 0");

        String clause = "";
        OffsetDateTime cts = null;
        long cid = 0;
        if (cursor != null && !cursor.isBlank()) {
            if (offset != 0) throw ApiException.validation("use either cursor or offset, not both");
            Object[] c = decodeCursor(cursor);
            cts = (OffsetDateTime) c[0];
            cid = (Long) c[1];
            clause = CURSOR_CLAUSE;
        }
        var spec = jdbc.sql(STATEMENT_SQL.formatted(clause)).param("wallet", walletId).param("limit", limit + 1).param("offset", offset);
        if (cts != null) spec = spec.param("c_ts", cts).param("c_id", cid);   // limit + 1 rows tells us whether there is a next page

        List<Map<String, Object>> rows = spec.query((rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("entry_id", rs.getLong("entry_id"));
            m.put("transfer_id", rs.getLong("transfer_id"));
            m.put("direction", rs.getString("direction"));
            m.put("amount", rs.getLong("amount"));
            m.put("created_at", rs.getObject("created_at", OffsetDateTime.class));   // kept as a value for the cursor, stringified below
            m.put("type", rs.getString("type"));
            m.put("status", rs.getString("status"));
            m.put("note", rs.getString("note"));
            m.put("counterparty_account_id", rs.getLong("counterparty_account_id"));
            m.put("counterparty", rs.getString("counterparty"));
            return m;
        }).list();

        boolean hasMore = rows.size() > limit;
        if (hasMore) rows = rows.subList(0, limit);
        String next = null;
        if (hasMore) {
            var last = rows.get(rows.size() - 1);
            next = encodeCursor((OffsetDateTime) last.get("created_at"), (Long) last.get("entry_id"));
        }
        for (var r : rows) r.put("created_at", r.get("created_at").toString());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("wallet_id", walletId);
        out.put("items", rows);
        out.put("limit", limit);
        out.put("offset", offset);
        out.put("next_cursor", next);
        return out;
    }

    static String encodeCursor(OffsetDateTime ts, long entryId) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString((ts + "|" + entryId).getBytes(StandardCharsets.UTF_8));
    }

    static Object[] decodeCursor(String cursor) {
        try {
            String[] parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("\\|");
            return new Object[]{OffsetDateTime.parse(parts[0]), Long.parseLong(parts[1])};
        } catch (RuntimeException e) {
            throw ApiException.validation("invalid cursor");
        }
    }

    /** GET /transfers/{id}. callerUserId == null means an admin is asking. */
    public Map<String, Object> transferDetail(long id, Long callerUserId) {
        record Head(Map<String, Object> m, Long fromUser, Long toUser) {}
        Head h = jdbc.sql("""
                SELECT t.id, t.type, t.status, t.amount, t.from_account_id, t.to_account_id, t.initiated_by, t.note, t.reverses_transfer_id, t.created_at,
                       fa.user_id AS from_user, ta.user_id AS to_user
                FROM transfers t JOIN accounts fa ON fa.id = t.from_account_id JOIN accounts ta ON ta.id = t.to_account_id
                WHERE t.id = :id""").param("id", id)
                .query((rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("transfer_id", rs.getLong("id"));
                    m.put("type", rs.getString("type"));
                    m.put("status", rs.getString("status"));
                    m.put("amount", rs.getLong("amount"));
                    m.put("from_account_id", rs.getLong("from_account_id"));
                    m.put("to_account_id", rs.getLong("to_account_id"));
                    m.put("note", rs.getString("note"));
                    m.put("reverses_transfer_id", rs.getObject("reverses_transfer_id", Long.class));
                    m.put("created_at", rs.getObject("created_at", java.time.OffsetDateTime.class).toString());
                    return new Head(m, rs.getObject("from_user", Long.class), rs.getObject("to_user", Long.class));
                }).optional().orElseThrow(() -> ApiException.notFound("transfer"));
        if (callerUserId != null && !callerUserId.equals(h.fromUser()) && !callerUserId.equals(h.toUser())) {
            throw ApiException.notFound("transfer");   // not yours: indistinguishable from missing
        }
        var entries = jdbc.sql("SELECT id, account_id, direction, amount, created_at FROM ledger_entries WHERE transfer_id = :id ORDER BY id")
                .param("id", id).query((rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("entry_id", rs.getLong("id"));
                    m.put("account_id", rs.getLong("account_id"));
                    m.put("direction", rs.getString("direction").trim());
                    m.put("amount", rs.getLong("amount"));
                    m.put("created_at", rs.getObject("created_at", java.time.OffsetDateTime.class).toString());
                    return m;
                }).list();
        var history = jdbc.sql("SELECT old_status, new_status, changed_by, changed_at FROM transfer_status_audit WHERE transfer_id = :id ORDER BY id")
                .param("id", id).query((rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("old_status", rs.getString("old_status"));
                    m.put("new_status", rs.getString("new_status"));
                    m.put("changed_by", rs.getString("changed_by"));
                    m.put("changed_at", rs.getObject("changed_at", java.time.OffsetDateTime.class).toString());
                    return m;
                }).list();
        Map<String, Object> out = new LinkedHashMap<>(h.m());
        out.put("entries", entries);
        out.put("status_history", history);
        return out;
    }
}
